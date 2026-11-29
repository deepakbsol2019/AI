# Global application assistant

The replacement is a shared Angular launcher/panel backed by provider-neutral, registered application actions. It supersedes the old persistent AI Help page and Book RAG support-chat orchestration. The supplied structure PDF is design context; the self-contained implementation request defines the behavior.

## User flow

The application root mounts one deferred assistant component, outside routed page lifetimes. Users with active `ASSISTANT.USE` permission see its bottom-right launcher on application pages. Opening, closing or minimizing the panel does not cancel its active run. The root coordinator retains transient request/execution feedback across route navigation and moves the same view into an active native viewer dialog when needed; it does not create another assistant instance.

The user submits text. The configured provider chooses a permitted registered action, the backend validates it, and either a registered backend handler executes it or Angular claims and performs a frontend action. A completed-action receipt is recorded only after actual handler completion or a correlated Angular completion acknowledgment. The panel displays results and missing-input/selection questions transiently. It stores no conversation or result list in browser persistence.

For `Show the XYZ PDF` or `I want to view the Java book`, the assistant searches authorized records when it lacks a selected matching record, uses the actual returned ID, and opens the existing PDF viewer. Opening/viewing a book means reading its PDF; explicit book-details requests still use `OPEN_BOOK`. Missing or ambiguous targets enter `WAITING_USER`. Topics and other views are separate requested operations, not automatic extras. The model selects actions; the server's scope fence prevents unrelated view actions and repeated completed actions.

The same launcher is available on authorized pages with context from the actual route and active surface: Home's PDF or CSV/Excel tab, the reader/topics dialog, standalone spreadsheet viewer, and account/upload pages. Page context is input, not a new action catalog. Only registered actions can execute; the assistant does not invent a download route or CSV-editing capability. Drafts and conversation displays are scoped in memory while the root coordinator preserves a running action through navigation.

The UI requests background execution on the existing endpoints and polls the owned run while the backend is processing. Transient sequenced progress reports actual execution milestones: preparing an action, searching, the real result count, choosing among matches, preparing/opening the viewer, and confirmed completion. A slow search/provider call no longer blocks the chat from displaying progress. No timer fabricates intermediate results. PDF success requires the existing reader's ready callback; load errors or interrupted opening produce failure instead of a successful viewer receipt.

## Registered actions

| v1 action | Executor / handler key | Existing behavior |
| --- | --- | --- |
| `OPEN_HOME` | FRONTEND / `frontend.home` | Existing Angular Home route `/`. |
| `SEARCH_BOOKS` | BACKEND / `backend.searchBooks` | `SearchService.searchBooks`, existing query semantics and tenant-scoped records. Bounded result metadata remains transient. |
| `OPEN_BOOK` | FRONTEND / `frontend.openBook` | Existing Home book selection/details. |
| `VIEW_PDF` | FRONTEND / `frontend.viewPdf` | Existing Home whole-book reader, acknowledged after the viewer is ready. |
| `SHOW_TOPICS` | FRONTEND / `frontend.showTopics` | Existing topics view for the resolved book. |

Each binding fixes the action key/version, executor, handler key, permission key and accepted input schema. Metadata cannot select arbitrary Java methods, SQL, URLs or Angular handlers. The JSON-Schema validator deliberately supports a bounded explicit dialect; unsupported contracts cannot be enabled. Adding a changed action version requires a working compiled handler contract. Used definitions cannot be rewritten; enabled state can be revoked.

## Permissions and private ownership

The existing `permissions`, `roles`, `role_permissions`, `tenant_memberships` and `user_roles` mappings remain the only ACL. The migration seeds `ASSISTANT.USE`, five separate `ASSISTANT.<ACTION_KEY>` entries, and `ASSISTANT.MANAGE`. Assistant action permissions require the assistant-use view prerequisite. Existing book view/read/resource policies also apply.

The existing reserved system `SUPER_USER` receives the assistant mappings without a new account or role. Super Admin uses the existing cross-tenant Role Management and User Details/role-assignment flows to grant or revoke access for a target user. New assistant entries appear in the existing permission list. Non-delegable assistant entries cannot be assigned by an ordinary role manager. Normal role/user version changes and session invalidation make revocations effective on subsequent protected calls.

Backend calls validate the current session, assistant-use, exact action permission and resource ownership. Visibility is not authorization. Book IDs must be selected input or real results from the owned run; model guesses do not authorize resources. Configuration administration additionally requires the reserved Super Admin identity and `ASSISTANT.MANAGE`. Private run/history access always derives authenticated user and tenant, including for Super Admin.

## Provider configuration

The initial registered adapter is `ollama`, using the provider's `/api/chat` protocol. It translates either `STRUCTURED_JSON` decisions or `NATIVE_TOOLS` calls into the same application contract. An adapter/model/mode must pass its real action-selection probe before enabling; an HTTP ping or a model name alone is insufficient. Configuration edits clear verification and disable the configuration. Verification is bound to a fingerprint of the tested endpoint, provider, adapter, model, mode, options and secret reference.

The seeded `default` configuration is disabled and illustrates `qwen2.5:7b` at `http://127.0.0.1:11434`. That address is correct only when the backend and provider share the host; use the actual deployment's reachable endpoint. Super Admin opens `/user/assistant`, saves disabled settings, tests/verifies the model, then enables the verified configuration. Provider mode support is tested independently; do not enable native mode from an assumption about the model family.

Credentials use the application's environment/property secret mechanism: `secret_ref` supports `env:ASSISTANT_SECRET_<NAME>` or a configured `assistant.secrets.<name>` property. No secret value is accepted in options, capabilities, endpoint userinfo or URL queries. Model snapshots contain safe settings, never credential values. The existing `app.ai.restricted-keywords` safeguard remains active for assistant input and shared upload extraction. Prompt/response logging advisors are removed, HTTP DTO string representations redact content, and normal JDBC/web logging remains at INFO.

## Persistence and execution

All five tables are required: `ai_model_config`, `assistant_action`, `assistant_run`, `assistant_step` and `assistant_history`. The [migration/schema guide](ASSISTANT_MIGRATION.md) gives exact columns, compatible identifiers, UTC connection settings, constraints, cascades, triggers and the matching ER diagram.

Runs persist original request/input context, safe model settings and state. Steps persist action inputs, version, provider-call identity and state. Append-only history persists fixed completed-action labels and optional input snapshots. For no-input actions, history uses SQL NULL. Search/topic lists, PDF content/bytes, model-response bodies and full action outputs are never written into these tables, audit payloads or permanent caches. Transient results are reauthorized before being returned after a permission change.

`request_key` deduplicates a submission; inconsistent input reuse conflicts and foreign ownership remains inaccessible. Run/step/action rows are coordinated in transactions. Frontend steps require a first successful claim before UI execution, then an acknowledgment naming the expected run, step, action and version. Duplicate matching acknowledgments do not duplicate history or next-action dispatch; invalid or late transitions are rejected. Backend read execution and completion coordinate with current action metadata under a transaction. Provider network calls do not hold database row locks.

Planned `step_no` and confirmed `action_order` are distinct. `UNIQUE(step_id)` and the same-run composite foreign key protect completion history. These constraints do not promise exactly-once side effects across process/network failure. An uncertain claim is not automatically redispatched. Closing/minimizing the panel and route navigation do not send cancel requests. The protected cancel API only cancels remaining work and does not undo completed actions.

Runtime provider context/results are bounded to 256 runs per process and 30 minutes. They are not recoverable chat history. Use a single backend instance or sticky run routing; an instance without the transient context returns the durable status without failing a healthy run elsewhere or replaying it. Reconnect to the owning instance or submit a new explicit request after a restart/expired context. No distributed permanent output cache is introduced.

## API surface

All paths start `/api/assistant`, use the existing bearer/CSRF conventions and return no-store responses.

| Route | Purpose |
| --- | --- |
| `GET /capabilities` | Own assistant availability, management flag and permitted registered actions. |
| `POST /runs` | `{requestKey,message,uiContext?}`; optional `?background=true` returns promptly. Context accepts only `page`, `pageTitle`, `activeTab`, `selectedBookId`. User identity is never client supplied. |
| `GET /runs/{runId}` | Owned run state, input/action history, transient `progress:[{sequence,code,message}]`, `processing` and currently authorized result/choice feedback. |
| `POST /runs/{runId}/continue` | Explicit missing text or selected real candidate ID; supports `?background=true`. |
| `POST /runs/{runId}/steps/{stepId}/claim` | Atomically authorize one frontend dispatch. |
| `POST /runs/{runId}/steps/{stepId}/ack` | Correlated `SUCCEEDED`/`FAILED` completion; supports `?background=true` for further planning. |
| `GET /books/{bookId}?runId=...&stepId=...` | Resolve only the matching owned claimed frontend action's book. |
| `POST /runs/{runId}/cancel` | Cancel remaining owned work without replay/undo. |
| `GET /admin/models`, `PUT /admin/models/{configKey}` | Super Admin model settings. |
| `POST /admin/models/{configKey}/verify` | Real configured adapter/model/mode probe; optional enable after success. |
| `GET /admin/actions`, `PUT /admin/actions/{key}/{version}` | Registered metadata and enable/revoke state; no arbitrary executable code. |

## Legacy inventory and preservation boundary

Removed runtime code includes both legacy AI controllers, `AiBookSupportService*`, `ChatService*`, conversation/task/confirmation orchestration, the old callback registry/token-budget adapter, chat DTOs/PDF exporter, old chat prompt and chat-only font resources. The Angular AI Help route/page/API, header launcher link and its obsolete tests are removed. There were no independent legacy assistant jobs; required upload and user-deletion workers remain shared.

The forward retirement migration removes only `ai_support_turns`, `ai_chat_messages`, `ai_chat_preferences` and `ai_chat_pages`, the exact 13 obsolete method/path registrations, and unshared `AI_HELP.CHAT`/`AI_HELP.VIEW` entries/mappings after dependency checks. No replacement table name overlaps a legacy table. Historical applied migration files remain unchanged. Shared ACL, users, roles, books, worksheets, uploaded artifacts and deletion jobs remain intact.

All **51** annotated service tools and their metadata remain available independently. [AI_TOOL_INVENTORY.md](AI_TOOL_INVENTORY.md) maps relocation to `com.book.tools`, `com.book.retrieval`, `com.book.search.tool` and `com.book.extraction`. Extraction's provider boundary, supporting Spring AI/PDF libraries, prompts and business behavior remain. Those retained tools are not automatically exposed as replacement actions.

An ignored source archive was saved before removing the obsolete module (`target/legacy-assistant-source-20261129-131327.zip`). It is a source rollback aid, not a database backup. The [operator migration guide](ASSISTANT_MIGRATION.md) requires a private full database dump, legacy-data export and validated staging restore before the destructive retirement script. No configured-application database migration or deployment is implied by repository tests.

## Verification

### Page context, progress and real book navigation

Manual acceptance steps (use an account with assistant/search/PDF permissions and an enabled verified model):

1. Open the AI panel on Home, then switch between PDF and CSV/Excel. Check the assistant's page/tab context; repeat on My Uploads and a spreadsheet viewer.
2. Ask `I want to view the Java book`. Watch the progress timeline while the request runs. With one matching book, the existing PDF reader should open and display that book before the chat records completion.
3. Use a title with multiple authorized matches. Check that the assistant lists real candidates and waits. Choose one and verify that the reader opens that candidate, with no guessed document or unrelated topics view.
4. Search for a nonexistent title. Expect an explicit no-match message and suggestions to refine the title/search or add the book. No viewer should open.
5. Request `Show book details` or `Show topics for this book` to check those views remain separate. Test a failed PDF download and closing/changing the reader during loading: a successful viewer completion must not be recorded.
6. Navigate while a request is running, then close and reopen the AI panel. Progress and completion should survive; refreshing status or retrying an acknowledgment must not reopen an already claimed view.

The progress stream and scoped conversations remain memory-only. This follow-up requires no new database migration, chat-output table, browser-persistent transcript, model enablement or permission expansion.

Follow-up verification on 29 November 2026:

| Check | Result |
| --- | --- |
| Fresh backend Maven `verify` | **954 tests run, zero failures/errors, ten existing skips**; Spring Boot JAR packaged. |
| Full Angular suite | **354/354 tests across 54 files**. |
| Frontend production build | Passed; **458.96 kB initial / 99.31 kB estimated transfer**. The existing reader CSS warning remains. |
| Actual local Ollama `qwen2.5:7b`, `STRUCTURED_JSON` | **Nine checks passed**, including the exact Java-book wording from CSV-tab context, a real synthetic search result and its PDF viewer ID. No real user records or UI actions were used in this probe. |
| Repository whitespace | Both checks passed. |

New regressions cover non-blocking progress during gated provider/search execution, trusted tenant context on background workers, continuation/ACK races, wordings for requested views, real-choice dispatch, page/tab conversation restoration, authentication changes during asynchronous navigation, and interrupted/superseded reader loading. The authenticated HTTP fixtures still enforce the existing action/resource permissions. Browser pixel/manual walkthrough checks were not performed; reader rendering and HTTP in Angular integration fixtures use test doubles.

Logs: backend `target/assistant-page-progress-full-verify.log`, `target/assistant-page-progress-provider-live.log`; frontend `tmp/assistant-page-progress-full-tests.log`, `tmp/assistant-page-progress-production-build.log`.

Previous replacement/button verification on 29 November 2026 (follow-up results recorded below):

| Check | Result |
| --- | --- |
| Full backend Maven `verify` | **908 tests run, zero failures/errors, ten skips**, executable Spring Boot JAR packaged. Fresh main/test compilation; local Maven cache retained. |
| Frontend strict app/spec TypeScript | Both passed. |
| Full Angular suite | **342/342 tests across 54 files**, including immediate AI-button opening while access refresh is pending. |
| Frontend production build | Passed; **458.96 kB initial / 99.26 kB estimated transfer**, below the unchanged 500 kB initial warning limit. Only the existing reader CSS warning remains (7.74 kB; below its 8 kB error limit). |
| Native MySQL clean/upgrade/rerun proof | **65 assertions passed**, including the five tables, composite FKs, state/order/uniqueness checks, UTC defaults, append-only history, registered-version immutability before use/after owner purge, stale repeatable-read snapshots, account cascades and shared legacy-ACL preservation. |
| Actual local Ollama `qwen2.5:7b`, `STRUCTURED_JSON` | **Six checks passed**: adapter verification, search-first named PDF selection, title query, actual selected fixture ID, requested Home action and action-input schemas. Uses synthetic tenant-scoped H2 records. |
| Packaged legacy boundary | **Zero** legacy `com/book/ai` classes/old support prompt; 34 replacement class files and required relocated shared classes present. Actual Spring AI callback-schema generation verifies all **51 retained tool definitions**. |
| Repository whitespace checks | Both passed. |

The full backend suite includes the new transactional/retry/scope/provider cases and ten real bearer/CSRF/controller cases with provider responses stubbed. They cover no-use denial before provider invocation, hidden action/resource denial, Super Admin cross-tenant grant/revoke and token invalidation, private ownership even for privileged users, claimed book lookup, real fixture IDs, ambiguous/missing targets, request/claim/ACK deduplication, revocation before execution/claim/ACK and before returning cached results, wrong/late transitions, cancellation and unknown-runtime behavior. PDF titles containing Home or Topics cannot invent additional goals. Existing upload/search/deletion/user/security tests remain in the same full run.

Frontend checks cover one root instance, granted/ungranted launcher states across routes, panel controls, navigation continuity, safe failed-ACK retry without reopening the UI, explicit GET-only status refresh, permission revocation, existing permission-list prerequisites, configuration save/verify/enable behavior and real Home selection/topics/reader component integration. Viewer rendering and HTTP are test doubles in those frontend fixtures; those tests do not establish browser pixel geometry.

The ten backend skips are the existing optional cases, including the Windows symbolic-link privilege limitation from file cleanup. Browser/mobile pixel and native-dialog interaction checks were not performed. The real provider smoke verifies adapter decisions separately from the authenticated HTTP/UI fixtures; it is not a running production browser session or a real-user mutation claim. Native tool parsing has synthetic adapter tests, but live native-mode model support was not verified; admin verification must pass for the actual selected mode before enabling it. Model output remains untrusted and can be wrong, so server-side schemas, advertised-action checks, permissions, scope and real-record checks remain mandatory.

The optional `tools/VerifyAssistantMysql.java` creates only uniquely named, prefix-checked scratch schemas, reads the configured application's shared DDL read-only and removes its scratch schemas. `tools/VerifyAssistantProvider.java` performs the real-provider smoke without accessing the configured application database or opening a viewer. Logs: backend `target/replacement-assistant-full-verify.log`, `target/replacement-assistant-mysql-check.log`, `target/replacement-assistant-provider-live.log`; frontend `tmp/replacement-assistant-{app-types,spec-types,full-tests-final,production-build-final}.log`.

The initial implementation delivery did not migrate the configured application database. During the later AI-button activation on 29 November 2026, only `20261129_global_assistant.sql` was applied after saving the existing permission catalog and an audit under `.local/db-backups/assistant-button-20261129-101204-833/`. The local database now has all five replacement tables, seven active assistant permissions and thirteen private routes. The existing reserved SUPER_USER role received its assistant grants. Existing user/role/document/upload/legacy-chat row counts were verified unchanged; ordinary-user assignments were not expanded.

The legacy-retirement migration has not been applied: existing private chats remain until the separate documented maintenance backup and retirement procedure is performed. No private chat contents were exported during additive button activation. Model enablement was not changed; Super Admin still uses Assistant settings to verify and enable the configured provider before requesting AI responses. Sign out and sign in after the new permission seed so the existing session fingerprint can refresh.

The global launcher visibly reads **AI**. For an authorized account, clicking it opens the chat box immediately while access is refreshed; closing the box during that refresh keeps it closed, and denied/revoked access hides the launcher. The single root instance and backend permission checks remain in place.

The button follow-up changed only frontend `assistant.component.html`, `assistant.component.css`, `assistant.service.ts` and the component/service specs. Its final full suite and production build passed; logs are `tmp/assistant-ai-button-full-tests.log` and `tmp/assistant-ai-button-production-build.log`.

## Changed files

- New backend module: `src/main/java/com/book/assistant/` (controller, models, service, repository, access/input/schema/scope checks, registered handlers and provider adapters).
- New backend verification: `src/test/java/com/book/assistant/`; `src/test/java/com/book/tools/ReusableToolPreservationTests.java`; `src/test/java/com/book/user/AssistantSchemaMigrationTests.java`, `AssistantMigrationTestSupport.java`; `tools/VerifyAssistantMysql.java`, `tools/VerifyAssistantProvider.java`.
- Shared relocations: `src/main/java/com/book/tools/ApplicationServiceTools.java`, `tools/dto/ApplicationToolRequests.java`, `search/tool/BookSearchToolMetadata.java`, `retrieval/BookRetrievalService*.java`, `extraction/BookPageAnalysisService.java`, `extraction/BookPageAnalyzer.java`, `config/ExtractionChatConfiguration.java`, and relocated `src/test/java/com/book/retrieval/BookRetrievalServiceTests.java`.
- Integration: `extraction/BookMetadataExtractionService.java`, `search/service/impl/SearchServiceImpl.java`, `user/service/AuthorizationService.java`, existing extraction/upload/repository tool imports/tests, user auth fixtures/schema-count/SUPER_USER/role HTTP tests, and `src/main/resources/application.properties` (UTC pool initialization and non-content advisor logging; existing safeguard preserved).
- Migrations: `src/main/resources/db/manual/20261129_global_assistant.sql`, `20261129_retire_legacy_assistant.sql`.
- New frontend feature: `src/app/features/assistant/` (API, root coordinator, workspace dispatcher, launcher/panel/settings and tests).
- Frontend integration: application root TS/template/tests and route wiring, header template/tests, existing Home component/reader integration tests, and existing user routes/navigation/role catalog/User Details tests and links. Six `features/ai-help` files and the old route/header link are removed.
- Documentation: this guide, `ASSISTANT_MIGRATION.md`, `AI_TOOL_INVENTORY.md`, both READMEs, and explicit historical notices on the superseded assistant guides. No already-applied migration history was rewritten.
