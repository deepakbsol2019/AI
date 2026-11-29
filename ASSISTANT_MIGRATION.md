# Global assistant migration and recovery

This is the manual deployment procedure for the replacement described in [GLOBAL_ASSISTANT.md](GLOBAL_ASSISTANT.md), not an execution log. The implementation does not run these commands against the configured application database. The migration mechanism remains the repository's versioned SQL files under `src/main/resources/db/manual/`; historical, already-applied files are unchanged.

## Scope and order

The target is MySQL **8.0.16 or later**, with InnoDB, enforced `CHECK` constraints, JSON support and trigger privileges. Apply all existing authentication, role-management and business-schema migrations first. A clean deployment may run their historical chain and then this forward replacement; the old assistant tables created by that chain are removed at retirement.

Use a maintenance window:

1. Drain requests and stop the old application and its workers through the existing deployment or IDE controls. Stop uploads and permission changes as well. Do not leave a second application instance writing to this database.
2. Verify the selected database and save the complete backup, legacy-table export and ACL snapshot below. Validate the full dump by restoring it to a separate staging database before dropping legacy data.
3. Apply `20261129_global_assistant.sql`. This creates all five replacement tables and their constraints, triggers, ACL entries and handler metadata. It is additive to shared application data. The default provider remains disabled.
4. Deploy the replacement backend and frontend artifacts while the application remains stopped. Retained service `@Tool` methods and shared business tables remain available.
5. Apply `20261129_retire_legacy_assistant.sql` before starting the replacement application. It removes the four legacy-only tables and the exact inventoried obsolete route/permission mappings.
6. Verify the schema, shared-record counts and ACL checks below. Start the replacement application, configure the deployment's actual provider endpoint/secret reference, and verify the adapter/model through its protected administration API before enabling it. Existing users whose grants changed must authenticate again under the application's normal session invalidation rules.

MySQL DDL implicitly commits. The two files are forward migrations, not one transaction that can roll back table drops. Do not use `mysql --force`; stop and investigate a nonzero exit status. Reapplying the files preserves existing model settings, action definitions, disabled entries and shared permission references. Reapplying is not a substitute for reviewing a partially failed deployment.

## Private client authentication

The commands below are PowerShell and use the installed MySQL clients. The repository's default database is `search_book_download`; set `$dbName` to the database selected by the actual deployment's `DB_URL` if it differs. A JDBC hostname is interpreted from the backend host, not the user's browser.

Use an existing private MySQL login path, or create one interactively. The password is entered at the client prompt and is not placed in a command argument, script, transcript or repository file.

```powershell
$repo = 'C:\workspace\backend\Book_Search\Book-Search-Download'
$mysql = (Get-Command mysql.exe -ErrorAction Stop).Source
$dump = (Get-Command mysqldump.exe -ErrorAction Stop).Source
$loginEditor = (Get-Command mysql_config_editor.exe -ErrorAction Stop).Source
$dbName = 'search_book_download'
$loginPath = 'book-assistant-migration'

# Omit this setup when the private login path already exists.
$migrationHost = Read-Host 'MySQL host as reached from this computer'
$migrationUser = Read-Host 'MySQL migration account'
& $loginEditor set "--login-path=$loginPath" "--host=$migrationHost" --port=3306 "--user=$migrationUser" --password
if ($LASTEXITCODE -ne 0) { throw 'Could not configure the private MySQL login path.' }

$auth = @("--login-path=$loginPath")
& $mysql @auth --default-character-set=utf8mb4 "--database=$dbName" --batch --skip-column-names --execute="SET time_zone='+00:00'; SELECT DATABASE(),VERSION(),@@session.time_zone;"
if ($LASTEXITCODE -ne 0) { throw 'Database identity or UTC preflight failed.' }
```

If the deployment already uses a private administrator-managed option file, substitute the following `$auth`. Keep this option first after the executable, as the examples do. The option file and the login-path store are credential material and must remain outside the repository and backup exports.

```powershell
$auth = @('--defaults-extra-file=C:/private/mysql/book-migration.cnf')
```

Use the actual port when it differs from 3306. The selected migration account needs the DDL, trigger and data/catalog privileges required by these files, plus sufficient privileges to export and validate the backup. This does not grant those privileges to an application user.

## Backup and export before retirement

The following creates a private ignored backup directory under the backend workspace and restricts inherited access to the current Windows account. Use the organization's approved encrypted backup destination instead when required by its existing storage policy. Keep the directory outside version control.

```powershell
if ($dbName -notmatch '^[A-Za-z0-9_]+$') { throw 'Use a simple verified database identifier in this procedure.' }
$stamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss')
$backupDir = Join-Path $repo ('.local\db-backups\assistant-replacement-' + $stamp)
New-Item -ItemType Directory -Path $backupDir -ErrorAction Stop | Out-Null
$operatorIdentity = [Security.Principal.WindowsIdentity]::GetCurrent().Name
& icacls.exe $backupDir /inheritance:r /grant:r "${operatorIdentity}:(OI)(CI)F" | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Could not restrict backup-directory access.' }

$fullDump = Join-Path $backupDir 'before-replacement-full.sql'
& $dump @auth --single-transaction --routines --triggers --hex-blob --no-tablespaces --set-gtid-purged=OFF --default-character-set=utf8mb4 "--result-file=$fullDump" $dbName
if ($LASTEXITCODE -ne 0) { throw 'Complete database backup failed. Do not retire legacy data.' }

$legacyTables = @(& $mysql @auth --batch --raw --skip-column-names "--database=$dbName" --execute="SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('ai_support_turns','ai_chat_messages','ai_chat_preferences','ai_chat_pages') ORDER BY table_name;")
if ($LASTEXITCODE -ne 0) { throw 'Legacy table inventory failed.' }
if ($legacyTables.Count -gt 0) {
    $legacyDump = Join-Path $backupDir 'legacy-assistant-tables.sql'
    & $dump @auth --single-transaction --hex-blob --no-tablespaces --set-gtid-purged=OFF --default-character-set=utf8mb4 "--result-file=$legacyDump" $dbName @legacyTables
    if ($LASTEXITCODE -ne 0) { throw 'Legacy assistant export failed.' }
}

$aclDump = Join-Path $backupDir 'before-replacement-acl-rows.sql'
& $dump @auth --single-transaction --no-create-info --skip-triggers --hex-blob --no-tablespaces --set-gtid-purged=OFF --default-character-set=utf8mb4 "--result-file=$aclDump" $dbName permissions api_endpoints endpoint_permissions role_permissions
if ($LASTEXITCODE -ne 0) { throw 'ACL snapshot failed.' }

Get-ChildItem -LiteralPath $backupDir -Filter '*.sql' | Get-FileHash -Algorithm SHA256 | Export-Csv -LiteralPath (Join-Path $backupDir 'sha256.csv') -NoTypeInformation
```

`--result-file` lets the MySQL client write the original UTF-8 dump directly. Do not replace it with PowerShell 5 output redirection, which can change encoding. Preserve a pre-change count of users, tenants, roles, memberships, document/spreadsheet records, the four legacy tables and their exact ACL rows with the deployment record. The full database dump is the recovery source; the ACL-only export is a review artifact, not a script to apply indiscriminately over later grants.

The legacy export deliberately contains old user messages, model responses and support state because it is a restricted migration/recovery artifact. This is the exception for preserving historical data before its authorized retirement. It is not a replacement application table, application log, permanent runtime cache or new action history. Never import those outputs into any of the five new tables or send the export to the model. Apply the existing backup retention and access policy to it.

## Restore into staging before applying the migration

Use a separate database name and keep the staging application stopped. The full dump above does not use `--databases`, so it can be restored into the explicitly selected staging database without a generated `USE` pointing at production. Review the dump header and any routines/triggers for environment-specific references before import.

```powershell
$stageName = 'assistant_replacement_restore_check'
if ($stageName -eq $dbName -or $stageName -notmatch '^[A-Za-z0-9_]+$') { throw 'Choose a distinct staging database name.' }
& $mysql @auth --execute="CREATE DATABASE IF NOT EXISTS $stageName CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
if ($LASTEXITCODE -ne 0) { throw 'Could not create the staging database.' }

$stageObjects = & $mysql @auth --batch --raw --skip-column-names --execute="SELECT (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$stageName') + (SELECT COUNT(*) FROM information_schema.routines WHERE routine_schema='$stageName') + (SELECT COUNT(*) FROM information_schema.events WHERE event_schema='$stageName');"
if ($LASTEXITCODE -ne 0 -or [int]$stageObjects -ne 0) { throw 'The staging schema must be empty before restoring the backup.' }

# Use the empty staging database, never a database with unrelated existing records.
$fullDumpForClient = $fullDump.Replace('\','/')
& $mysql @auth --default-character-set=utf8mb4 "--database=$stageName" "--execute=SOURCE $fullDumpForClient"
if ($LASTEXITCODE -ne 0) { throw 'Staging restore failed.' }
& $mysql @auth --batch "--database=$stageName" --execute="SET time_zone='+00:00'; SELECT DATABASE(),@@session.time_zone; SHOW TABLES; SELECT COUNT(*) AS users FROM users; SELECT COUNT(*) AS roles FROM roles; SELECT COUNT(*) AS role_assignments FROM user_roles;"
if ($LASTEXITCODE -ne 0) { throw 'Staging restore validation failed.' }
```

Compare the staging counts and selected non-content integrity checks with the pre-change record, including the restored legacy tables when they existed. Verify the hashes and restore success before proceeding. Exercise both migrations on this restored staging copy before applying them to the selected deployment database. Do not start a staging application with production mail/provider credentials or workers.

## Apply and inspect the replacement

These paths use the existing workspace location. `SOURCE` lets the MySQL client read UTF-8 and its `DELIMITER` trigger definitions directly. If a deployment copies the scripts elsewhere, use the verified absolute paths of those exact reviewed files.

```powershell
$createSql = (Join-Path $repo 'src\main\resources\db\manual\20261129_global_assistant.sql').Replace('\','/')
$retireSql = (Join-Path $repo 'src\main\resources\db\manual\20261129_retire_legacy_assistant.sql').Replace('\','/')

& $mysql @auth --default-character-set=utf8mb4 "--database=$dbName" "--execute=SOURCE $createSql"
if ($LASTEXITCODE -ne 0) { throw 'Replacement schema migration failed; keep the application stopped.' }

# Deploy the replacement artifacts here, with the application still stopped.
& $mysql @auth --default-character-set=utf8mb4 "--database=$dbName" "--execute=SOURCE $retireSql"
if ($LASTEXITCODE -ne 0) { throw 'Legacy retirement failed; keep the application stopped and review the backup.' }

& $mysql @auth --batch "--database=$dbName" --execute="SET time_zone='+00:00'; SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND (table_name='ai_model_config' OR table_name LIKE 'assistant_%' OR table_name IN ('ai_support_turns','ai_chat_messages','ai_chat_preferences','ai_chat_pages')) ORDER BY table_name; SELECT action_key,version,executor,handler_key,permission_key,enabled FROM assistant_action ORDER BY action_key,version; SELECT config_key,provider,adapter_key,model_name,tool_mode,enabled FROM ai_model_config; SELECT trigger_name FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name LIKE 'assistant_%' ORDER BY trigger_name;"
if ($LASTEXITCODE -ne 0) { throw 'Post-migration inspection failed.' }
```

Expected new tables are `ai_model_config`, `assistant_action`, `assistant_run`, `assistant_step` and `assistant_history`. None of the four legacy tables should remain. There are five compiled v1 action definitions and seven `ASSISTANT` ACL entries. The default model configuration remains disabled until successful provider verification; a rerun does not reset an already configured model.

The retirement file removes only the 13 inventoried legacy method/path registrations. An unknown/shared route, even under an old prefix, remains. `AI_HELP.CHAT`/`AI_HELP.VIEW` and their grants are removed only when their retained references permit it; unrelated permission entries, role identities, user-role assignments, accounts and business tables remain. An unexpected retained shared reference is reviewed rather than swept away.

Compare the shared-record counts with the pre-change snapshot. Verify `SHOW CREATE TABLE` for the five tables and all four assistant triggers. Check that model configurations expose no credential values, and test grant/revoke, private run ownership, a permitted action and a denied action through the application before enabling ordinary users. Production verification results and any remaining limits belong in [GLOBAL_ASSISTANT.md](GLOBAL_ASSISTANT.md).

## Recovery

If only an additive step failed before retirement, keep the application stopped, inspect the actual schema and fix the reported cause. The reviewed scripts are repeatable, but never rerun past a failure using `--force`.

The optional repository checker `tools/VerifyAssistantMysql.java` reads the configured loopback database's shared DDL without changing that database. It creates uniquely named `book_assistant_verify_<UTC>_clean|upgrade` scratch schemas, uses synthetic records, tests constraints/triggers/upgrade/reruns and removes those schemas. It is a development check, not the operator backup or a deployment command. It needs a configured local account with CREATE/DROP DATABASE privileges; it never grants them.

```powershell
# From the backend repository after the Maven dependency cache is available:
java '-Djava.io.tmpdir=target/test-tmp' -cp 'target/maven-repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar' tools/VerifyAssistantMysql.java
if ($LASTEXITCODE -ne 0) { throw 'Isolated native MySQL verification failed.' }
```

After legacy data has been dropped, rollback requires the saved data. Restore the pre-change full dump into a fresh isolated database first and repeat count/integrity validation. Then either use the validated restored database with the previous application release, or perform a coordinated restoration of the selected deployment database while every writer is stopped. The commands above demonstrate staging restore and intentionally do not issue a production `DROP DATABASE` or overwrite a live database.

A full restoration also restores historical user/role/permission catalogs. It would discard grants, runs or business changes committed after the snapshot. Reconcile such changes through an explicit deployment recovery procedure before resuming service. Do not apply the ACL-only dump over a running system, invent owner IDs for old chats, or copy old model responses into replacement action history. Keep the original dump, its hash record and the failed migration evidence until recovery is verified.

## Final schema and integrity rules

The exact executable DDL is [20261129_global_assistant.sql](src/main/resources/db/manual/20261129_global_assistant.sql). Its five tables retain every required column from the supplied design.

- All generated IDs and their FKs use **signed BIGINT**, matching the real `users.user_id`, `tenants.tenant_id` and Java `long`. The proposed string `assistant_run.user_id` is therefore BIGINT. MySQL forbids a `CHECK` on an AUTO_INCREMENT column; the backend supplies positive authenticated identifiers and validates referenced IDs.
- `assistant_run.tenant_id BIGINT NOT NULL` is added for the application's mandatory tenant-plus-owner isolation, with index `(tenant_id,user_id,id)` and a real tenant FK. The owner always comes from backend authentication.
- `version`, `step_no`, `action_version` and `action_order` retain unsigned INT storage; version and order checks reject zero. Run and step states have explicit checks. The `tool_mode` and executor checks retain provider/action contract boundaries.
- `created_at`, `updated_at` and `recorded_at` use automatic microsecond `DATETIME(6)` defaults; `updated_at` also has `ON UPDATE CURRENT_TIMESTAMP(6)`. The migration connections explicitly set `+00:00`; application JDBC already uses `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`, with Hibernate's JDBC time zone UTC. A deployment-supplied `DB_URL` must retain that behavior. `started_at`/`finished_at` remain nullable backend-supplied UTC times.
- There is **no FK on nullable `assistant_action.permission_key`**. It references existing permission codes through validated application lookup; the actual ACL uses numeric `permissions.permission_id` mappings. A NULL, missing, disabled or mismatched permission cannot authorize execution. Every seeded action has its actual `ASSISTANT.*` permission code.
- Models and referenced action versions have restrictive FKs. Every registered action version's contract is immutable from registration, including versions with no steps and versions whose owning run history was later removed by an authorized owner purge. The action trigger rejects contract edits without depending on a retained usage row; only `enabled` and its automatic update timestamp may change. Changed contracts require a new version backed by a registered, verified application handler. Provider/model configurations remain editable, with verification required before enabling changed settings.
- History retains its run FK **and** composite `(run_id,step_id) -> assistant_step(run_id,id)` FK. `(run_id,id)` is unique on steps. A history row cannot point at another run's step. `UNIQUE(step_id)` and `UNIQUE(run_id,action_order)` protect completion deduplication and confirmed ordering; planned `step_no` is separate.
- History insertion requires the current step to be SUCCEEDED. Direct UPDATE/DELETE is rejected by append-only triggers. Completion code updates the step and appends history in the same transaction. These constraints do not promise exactly-once UI/business execution; dispatch claims and acknowledgments still require the application state machine.
- Existing account/tenant hard deletion remains functional: owner FKs cascade to owned runs, runs cascade to steps/history, and the same-run history FK also cascades. MySQL's FK cascades do not fire child DELETE triggers, so an authorized owner purge is the deliberate exception to direct history deletion. A model or action definition with historical references cannot be deleted. Ordinary cancellation does not purge history.
- New storage contains request inputs, model/settings snapshots without secrets, planned action inputs/status and ordered completed-action labels/input snapshots. It has no output/message/result columns. Transient results and provider responses are not copied from the retired schema.

```mermaid
erDiagram
    users ||--o{ assistant_run : "user_id; owner purge CASCADE"
    tenants ||--o{ assistant_run : "tenant_id; tenant purge CASCADE"
    ai_model_config ||--o{ assistant_run : "model_config_id; RESTRICT"
    assistant_run ||--o{ assistant_step : "run_id; CASCADE"
    assistant_action ||--o{ assistant_step : "action_key + version; RESTRICT"
    assistant_run ||--o{ assistant_history : "run_id; CASCADE"
    assistant_step ||--o| assistant_history : "run_id + step_id; CASCADE"

    users {
        BIGINT user_id PK "existing signed global user ID"
    }
    tenants {
        BIGINT tenant_id PK "existing signed tenant ID"
    }
    ai_model_config {
        BIGINT id PK "signed AUTO_INCREMENT"
        VARCHAR_100 config_key UK
        VARCHAR_40 provider
        VARCHAR_64 adapter_key
        VARCHAR_255 model_name
        VARCHAR_2048 base_url
        VARCHAR_255 secret_ref "nullable reference only"
        VARCHAR_32 tool_mode
        JSON capabilities "nullable"
        JSON options "nullable"
        BOOLEAN enabled "default FALSE"
        DATETIME_6 created_at "automatic UTC"
        DATETIME_6 updated_at "automatic UTC on update"
    }
    assistant_action {
        VARCHAR_64 action_key PK "composite PK part 1"
        INT_UNSIGNED version PK "composite PK part 2; positive"
        TEXT description
        JSON input_schema
        VARCHAR_16 executor "FRONTEND or BACKEND"
        VARCHAR_128 handler_key "allowlisted registry key"
        VARCHAR_128 permission_key "nullable; no schema FK"
        BOOLEAN enabled "default FALSE"
        DATETIME_6 created_at "automatic UTC"
        DATETIME_6 updated_at "automatic UTC on update"
    }
    assistant_run {
        BIGINT id PK "signed AUTO_INCREMENT"
        CHAR_36 request_key UK
        BIGINT user_id FK
        BIGINT tenant_id FK "added tenant scope"
        BIGINT model_config_id FK
        JSON model_snapshot "settings only; no secrets or outputs"
        TEXT user_request
        JSON ui_context "nullable input context"
        VARCHAR_24 status "default PENDING"
        DATETIME_6 created_at "automatic UTC"
        DATETIME_6 started_at "nullable UTC"
        DATETIME_6 finished_at "nullable UTC"
        DATETIME_6 updated_at "automatic UTC on update"
    }
    assistant_step {
        BIGINT id PK "signed AUTO_INCREMENT; UNIQUE run_id,id"
        BIGINT run_id FK "UNIQUE run_id,step_no"
        INT_UNSIGNED step_no "positive planned order"
        VARCHAR_64 action_key FK "composite action FK part 1"
        INT_UNSIGNED action_version FK "composite action FK part 2"
        JSON arguments "inputs only; backend supplies empty object"
        VARCHAR_255 provider_call_id "nullable"
        VARCHAR_24 status "default PENDING"
        DATETIME_6 created_at "automatic UTC"
        DATETIME_6 started_at "nullable UTC"
        DATETIME_6 finished_at "nullable UTC"
        DATETIME_6 updated_at "automatic UTC on update"
    }
    assistant_history {
        BIGINT id PK "signed AUTO_INCREMENT"
        BIGINT run_id FK "also composite same-run step FK part 1"
        BIGINT step_id FK,UK "composite same-run step FK part 2"
        INT_UNSIGNED action_order "positive; UNIQUE run_id,action_order"
        VARCHAR_255 action_label
        JSON action_input "nullable; inputs only"
        DATETIME_6 recorded_at "automatic server UTC completion time"
    }
```

The diagram's external `users` and `tenants` boxes show only existing referenced identifiers; they are not new assistant tables. The two step/history edges express separate run ownership and the required composite same-run relationship, not independent `step_id` authorization.
