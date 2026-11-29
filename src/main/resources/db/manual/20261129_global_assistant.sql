-- Replacement assistant. Apply after the existing authentication/role migrations.
-- MySQL 8.0.16+; manual migration, repeatable without overwriting operator configuration.
-- IDs use signed BIGINT to match users.user_id, tenants.tenant_id and Java long.
-- Every connection must use UTC (existing JDBC connectionTimeZone=UTC and
-- forceConnectionTimeZoneToSession=true); these DATETIME(6) defaults are then UTC.
SET time_zone = '+00:00';

CREATE TABLE IF NOT EXISTS ai_model_config (
 id BIGINT NOT NULL AUTO_INCREMENT,
 config_key VARCHAR(100) NOT NULL,
 provider VARCHAR(40) NOT NULL,
 adapter_key VARCHAR(64) NOT NULL,
 model_name VARCHAR(255) NOT NULL,
 base_url VARCHAR(2048) NOT NULL,
 secret_ref VARCHAR(255) NULL,
 tool_mode VARCHAR(32) NOT NULL,
 capabilities JSON NULL,
 options JSON NULL,
 enabled BOOLEAN NOT NULL DEFAULT FALSE,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 PRIMARY KEY(id),
 UNIQUE KEY uk_assistant_model_config_key(config_key),
 CONSTRAINT ck_assistant_model_tool_mode CHECK(tool_mode IN ('NATIVE_TOOLS','STRUCTURED_JSON'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS assistant_action (
 action_key VARCHAR(64) NOT NULL,
 version INT UNSIGNED NOT NULL,
 description TEXT NOT NULL,
 input_schema JSON NOT NULL,
 executor VARCHAR(16) NOT NULL,
 handler_key VARCHAR(128) NOT NULL,
 permission_key VARCHAR(128) NULL,
 enabled BOOLEAN NOT NULL DEFAULT FALSE,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 PRIMARY KEY(action_key,version),
 CONSTRAINT ck_assistant_action_version CHECK(version > 0),
 CONSTRAINT ck_assistant_executor CHECK(executor IN ('FRONTEND','BACKEND'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS assistant_run (
 id BIGINT NOT NULL AUTO_INCREMENT,
 request_key CHAR(36) NOT NULL,
 user_id BIGINT NOT NULL,
 tenant_id BIGINT NOT NULL,
 model_config_id BIGINT NOT NULL,
 model_snapshot JSON NOT NULL,
 user_request TEXT NOT NULL,
 ui_context JSON NULL,
 status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 started_at DATETIME(6) NULL,
 finished_at DATETIME(6) NULL,
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 PRIMARY KEY(id),
 UNIQUE KEY uk_assistant_run_request(request_key),
 KEY ix_assistant_run_owner(tenant_id,user_id,id),
 CONSTRAINT fk_assistant_run_user FOREIGN KEY(user_id) REFERENCES users(user_id) ON DELETE CASCADE,
 CONSTRAINT fk_assistant_run_tenant FOREIGN KEY(tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE,
 CONSTRAINT fk_assistant_run_model FOREIGN KEY(model_config_id) REFERENCES ai_model_config(id),
 CONSTRAINT ck_assistant_run_status CHECK(status IN ('PENDING','RUNNING','WAITING_USER','SUCCEEDED','FAILED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS assistant_step (
 id BIGINT NOT NULL AUTO_INCREMENT,
 run_id BIGINT NOT NULL,
 step_no INT UNSIGNED NOT NULL,
 action_key VARCHAR(64) NOT NULL,
 action_version INT UNSIGNED NOT NULL,
 arguments JSON NOT NULL,
 provider_call_id VARCHAR(255) NULL,
 status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 started_at DATETIME(6) NULL,
 finished_at DATETIME(6) NULL,
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 PRIMARY KEY(id),
 UNIQUE KEY uk_assistant_step_order(run_id,step_no),
 UNIQUE KEY uk_assistant_step_run_id(run_id,id),
 CONSTRAINT fk_assistant_step_run FOREIGN KEY(run_id) REFERENCES assistant_run(id) ON DELETE CASCADE,
 CONSTRAINT fk_assistant_step_action FOREIGN KEY(action_key,action_version) REFERENCES assistant_action(action_key,version),
 CONSTRAINT ck_assistant_step_order CHECK(step_no > 0),
 CONSTRAINT ck_assistant_step_status CHECK(status IN ('PENDING','DISPATCHED','RUNNING','SUCCEEDED','FAILED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS assistant_history (
 id BIGINT NOT NULL AUTO_INCREMENT,
 run_id BIGINT NOT NULL,
 step_id BIGINT NOT NULL,
 action_order INT UNSIGNED NOT NULL,
 action_label VARCHAR(255) NOT NULL,
 action_input JSON NULL,
 recorded_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(id),
 UNIQUE KEY uk_assistant_history_step(step_id),
 UNIQUE KEY uk_assistant_history_order(run_id,action_order),
 CONSTRAINT fk_assistant_history_run FOREIGN KEY(run_id) REFERENCES assistant_run(id) ON DELETE CASCADE,
 CONSTRAINT fk_assistant_history_same_run FOREIGN KEY(run_id,step_id) REFERENCES assistant_step(run_id,id) ON DELETE CASCADE,
 CONSTRAINT ck_assistant_history_order CHECK(action_order > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Every registered action version's contract is immutable, even without retained steps.
-- Enabled may change to revoke dispatch immediately. New contracts require a new version.
-- Account/tenant hard deletion cascades owned input/action records. MySQL FK cascades
-- do not execute child DELETE triggers, preserving the existing account-purge workflow.
DELIMITER $$
DROP TRIGGER IF EXISTS assistant_action_used_immutable$$
CREATE TRIGGER assistant_action_used_immutable BEFORE UPDATE ON assistant_action FOR EACH ROW
BEGIN
 IF (NOT (NEW.action_key <=> OLD.action_key) OR NOT (NEW.version <=> OLD.version)
  OR NOT (NEW.description <=> OLD.description) OR NOT (NEW.input_schema <=> OLD.input_schema)
  OR NOT (NEW.executor <=> OLD.executor) OR NOT (NEW.handler_key <=> OLD.handler_key)
  OR NOT (NEW.permission_key <=> OLD.permission_key) OR NOT (NEW.created_at <=> OLD.created_at)) THEN
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Registered assistant action contracts are immutable; create a new version';
 END IF;
END$$
DROP TRIGGER IF EXISTS assistant_history_completed_only$$
CREATE TRIGGER assistant_history_completed_only BEFORE INSERT ON assistant_history FOR EACH ROW
BEGIN
 IF NOT EXISTS(SELECT 1 FROM assistant_step WHERE id=NEW.step_id AND run_id=NEW.run_id AND status='SUCCEEDED' FOR UPDATE) THEN
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Assistant history requires a completed step in the same run';
 END IF;
END$$
DROP TRIGGER IF EXISTS assistant_history_append_only_update$$
CREATE TRIGGER assistant_history_append_only_update BEFORE UPDATE ON assistant_history FOR EACH ROW
BEGIN
 SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Assistant history is append-only';
END$$
DROP TRIGGER IF EXISTS assistant_history_append_only_delete$$
CREATE TRIGGER assistant_history_append_only_delete BEFORE DELETE ON assistant_history FOR EACH ROW
BEGIN
 SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Assistant history is append-only; owner purge uses foreign-key cascade';
END$$
DELIMITER ;

INSERT INTO permissions(component_code,permission_code,display_name,permission_kind,prerequisite_permission_id,description,is_active,is_delegable,created_at)
SELECT 'ASSISTANT','ASSISTANT.USE','Use global AI assistant','VIEW',NULL,
 'Open the shared assistant panel and submit private application action requests',TRUE,FALSE,UTC_TIMESTAMP(6)
WHERE NOT EXISTS(SELECT 1 FROM permissions WHERE permission_code='ASSISTANT.USE');

INSERT INTO permissions(component_code,permission_code,display_name,permission_kind,prerequisite_permission_id,description,is_active,is_delegable,created_at)
SELECT 'ASSISTANT',s.code,s.name,'ACTION',v.permission_id,s.name,TRUE,FALSE,UTC_TIMESTAMP(6)
FROM permissions v CROSS JOIN (
 SELECT 'ASSISTANT.OPEN_HOME' code,'Assistant: open Home' name UNION ALL
 SELECT 'ASSISTANT.SEARCH_BOOKS','Assistant: search books' UNION ALL
 SELECT 'ASSISTANT.OPEN_BOOK','Assistant: open a book' UNION ALL
 SELECT 'ASSISTANT.VIEW_PDF','Assistant: open a PDF viewer' UNION ALL
 SELECT 'ASSISTANT.SHOW_TOPICS','Assistant: show book topics' UNION ALL
 SELECT 'ASSISTANT.MANAGE','Manage assistant model and action configuration'
) s WHERE v.permission_code='ASSISTANT.USE'
AND NOT EXISTS(SELECT 1 FROM permissions p WHERE p.permission_code=s.code);

-- Explicit grants for the existing reserved system identity; no role/account is created.
-- Non-delegable entries are assignable by SUPER_USER through existing role/user management.
INSERT INTO role_permissions(tenant_id,role_id,permission_id,is_explicit,created_at,updated_at)
SELECT r.tenant_id,r.role_id,p.permission_id,TRUE,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
FROM roles r CROSS JOIN permissions p
WHERE r.role_code='SUPER_USER' AND r.is_system=TRUE AND r.status='ACTIVE'
AND p.component_code='ASSISTANT' AND p.is_active=TRUE
AND (p.permission_kind='VIEW' OR EXISTS(SELECT 1 FROM permissions v WHERE v.permission_id=p.prerequisite_permission_id AND v.permission_kind='VIEW' AND v.is_active=TRUE))
AND NOT EXISTS(SELECT 1 FROM role_permissions rp WHERE rp.role_id=r.role_id AND rp.permission_id=p.permission_id);

INSERT INTO api_endpoints(service_code,http_method,path_pattern,description,is_public,is_active,created_at)
SELECT 'BOOK_SEARCH',s.method,s.path,s.description,FALSE,TRUE,UTC_TIMESTAMP(6) FROM (
 SELECT 'GET' method,'/api/assistant/capabilities' path,'Read own assistant availability' description UNION ALL
 SELECT 'POST','/api/assistant/runs','Submit an assistant action request' UNION ALL
 SELECT 'GET','/api/assistant/runs/{runId}','Read an owned assistant run' UNION ALL
 SELECT 'POST','/api/assistant/runs/{runId}/continue','Supply missing assistant request input' UNION ALL
 SELECT 'POST','/api/assistant/runs/{runId}/steps/{stepId}/claim','Claim a permitted frontend step once' UNION ALL
 SELECT 'POST','/api/assistant/runs/{runId}/steps/{stepId}/ack','Acknowledge a claimed frontend step' UNION ALL
 SELECT 'POST','/api/assistant/runs/{runId}/cancel','Cancel owned undispatched work' UNION ALL
 SELECT 'GET','/api/assistant/books/{bookId}','Resolve a permitted book for the assistant viewer' UNION ALL
 SELECT 'GET','/api/assistant/admin/models','Read assistant model configuration' UNION ALL
 SELECT 'PUT','/api/assistant/admin/models/{configKey}','Configure an assistant model' UNION ALL
 SELECT 'POST','/api/assistant/admin/models/{configKey}/verify','Verify configured provider and model support' UNION ALL
 SELECT 'GET','/api/assistant/admin/actions','Read registered assistant action definitions' UNION ALL
 SELECT 'PUT','/api/assistant/admin/actions/{actionKey}/{version}','Configure a registered assistant action version'
) s WHERE NOT EXISTS(SELECT 1 FROM api_endpoints e WHERE e.service_code='BOOK_SEARCH' AND e.http_method=s.method AND e.path_pattern=s.path);

INSERT INTO endpoint_permissions(endpoint_id,permission_id,created_at)
SELECT e.endpoint_id,p.permission_id,UTC_TIMESTAMP(6) FROM api_endpoints e JOIN permissions p ON p.permission_code='ASSISTANT.USE'
WHERE e.service_code='BOOK_SEARCH' AND e.path_pattern LIKE '/api/assistant/%'
AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.endpoint_id=e.endpoint_id AND ep.permission_id=p.permission_id);
INSERT INTO endpoint_permissions(endpoint_id,permission_id,created_at)
SELECT e.endpoint_id,p.permission_id,UTC_TIMESTAMP(6) FROM api_endpoints e JOIN permissions p ON p.permission_code='ASSISTANT.MANAGE'
WHERE e.service_code='BOOK_SEARCH' AND e.path_pattern LIKE '/api/assistant/admin/%'
AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.endpoint_id=e.endpoint_id AND ep.permission_id=p.permission_id);
INSERT INTO endpoint_permissions(endpoint_id,permission_id,created_at)
SELECT e.endpoint_id,p.permission_id,UTC_TIMESTAMP(6) FROM api_endpoints e JOIN permissions p ON p.permission_code='BOOKS.VIEW'
WHERE e.service_code='BOOK_SEARCH' AND e.path_pattern='/api/assistant/books/{bookId}'
AND NOT EXISTS(SELECT 1 FROM endpoint_permissions ep WHERE ep.endpoint_id=e.endpoint_id AND ep.permission_id=p.permission_id);

-- These v1 contracts correspond to compiled, allowlisted handlers. Never overwrite a registered version.
INSERT INTO assistant_action(action_key,version,description,input_schema,executor,handler_key,permission_key,enabled)
SELECT 'OPEN_HOME',1,'Open the existing Home page','{"type":"object","properties":{},"additionalProperties":false}',
 'FRONTEND','frontend.home',p.permission_code,TRUE FROM permissions p WHERE p.permission_code='ASSISTANT.OPEN_HOME'
AND NOT EXISTS(SELECT 1 FROM assistant_action WHERE action_key='OPEN_HOME' AND version=1);
INSERT INTO assistant_action(action_key,version,description,input_schema,executor,handler_key,permission_key,enabled)
SELECT 'SEARCH_BOOKS',1,'Search real authorized books using the requested text','{"type":"object","properties":{"query":{"type":"string","minLength":1,"maxLength":500}},"required":["query"],"additionalProperties":false}',
 'BACKEND','backend.searchBooks',p.permission_code,TRUE FROM permissions p WHERE p.permission_code='ASSISTANT.SEARCH_BOOKS'
AND NOT EXISTS(SELECT 1 FROM assistant_action WHERE action_key='SEARCH_BOOKS' AND version=1);
INSERT INTO assistant_action(action_key,version,description,input_schema,executor,handler_key,permission_key,enabled)
SELECT 'OPEN_BOOK',1,'Open the existing page for a resolved authorized book','{"type":"object","properties":{"bookId":{"type":"integer","minimum":1}},"required":["bookId"],"additionalProperties":false}',
 'FRONTEND','frontend.openBook',p.permission_code,TRUE FROM permissions p WHERE p.permission_code='ASSISTANT.OPEN_BOOK'
AND NOT EXISTS(SELECT 1 FROM assistant_action WHERE action_key='OPEN_BOOK' AND version=1);
INSERT INTO assistant_action(action_key,version,description,input_schema,executor,handler_key,permission_key,enabled)
SELECT 'VIEW_PDF',1,'Open the existing PDF viewer for a resolved authorized book','{"type":"object","properties":{"bookId":{"type":"integer","minimum":1}},"required":["bookId"],"additionalProperties":false}',
 'FRONTEND','frontend.viewPdf',p.permission_code,TRUE FROM permissions p WHERE p.permission_code='ASSISTANT.VIEW_PDF'
AND NOT EXISTS(SELECT 1 FROM assistant_action WHERE action_key='VIEW_PDF' AND version=1);
INSERT INTO assistant_action(action_key,version,description,input_schema,executor,handler_key,permission_key,enabled)
SELECT 'SHOW_TOPICS',1,'Show topics only when requested for a resolved authorized book','{"type":"object","properties":{"bookId":{"type":"integer","minimum":1}},"required":["bookId"],"additionalProperties":false}',
 'FRONTEND','frontend.showTopics',p.permission_code,TRUE FROM permissions p WHERE p.permission_code='ASSISTANT.SHOW_TOPICS'
AND NOT EXISTS(SELECT 1 FROM assistant_action WHERE action_key='SHOW_TOPICS' AND version=1);

-- Disabled deployment example only. Configure actual topology and verify through the admin API
-- before enabling. Secrets belong in the environment/secret resolver and secret_ref, never JSON.
INSERT INTO ai_model_config(config_key,provider,adapter_key,model_name,base_url,tool_mode,capabilities,options,enabled)
SELECT 'default','ollama','ollama','qwen2.5:7b','http://127.0.0.1:11434','STRUCTURED_JSON','{"verified":false}','{}',FALSE
WHERE NOT EXISTS(SELECT 1 FROM ai_model_config WHERE config_key='default');
