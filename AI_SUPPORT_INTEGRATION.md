# Historical Book RAG and application support chat

**Retired implementation.** This guide records the preceding assistant and its historical tests. The [global assistant replacement](GLOBAL_ASSISTANT.md) removes its controllers, orchestration, chat UI and exclusive tables. Retained service tools and upload extraction have moved to shared packages; see the [current tool inventory](AI_TOOL_INVENTORY.md). No endpoint or deployment instruction below should be used for the replacement.

This guide supersedes the acknowledgment-only generation contract in `PERSISTENT_CHATS_AND_VIEWERS.md`. Chat-page URLs, private history, PDF export and the existing file-deletion scope remain unchanged. The source package is **`com.book.ai`**, with lowercase `ai`; no uppercase parallel package was introduced.

## Existing endpoint and updated UI contract

Inspection found `AiBookSupportController` with `@RequestMapping("api")` and `GET /ai-support/chat`: the complete existing URL is **`GET /api/ai-support/chat`**, taking a raw string request body and returning a string. That compatibility method remains at the same URL. It uses the same pipeline, but changes requiring confirmation must use persistent POST chat.

The existing controller now also serves **`POST /api/ai-support/chat`** with JSON. The Angular AI Help client sends to this endpoint, using the existing configured API base, bearer/cookie transport and CSRF interceptor:

```json
{
  "pageId": 1,
  "revision": 1,
  "message": "Explain this book's quorum rule and show my profile",
  "clientMessageId": "a8b2f120-0e06-4616-b0ad-e424085209e3"
}
```

Optional `action` is `{tool, arguments, confirmationToken?, confirmationText?}`. Normal messages do not require an action selector. For a confirmed action the UI sends the server's exact tool/arguments/token, a fresh request UUID and, when required, the user's typed deletion phrase. A transport retry reuses its UUID.

Responses retain `pageId`, saved USER `message`, `acknowledgment`, `assistantStatus` and `revision`, adding saved `assistantMessage`, `sources`, actual `tools`, `artifacts` and optional `confirmation`. Status is `COMPLETED`, `NEEDS_INPUT`, `CONFIRMATION_REQUIRED` or `FAILED`. Only real replies are saved as ASSISTANT records. Model JSON task snapshots are kept separately from displayed prose, so short follow-up answers retain previously collected fields and resolved IDs.

The existing `/api/ai-help/pages*` and `/selection` routes continue to manage private metadata, message windows, selection, rename, Clean/Delete and PDF export. The old acknowledgment endpoint is preserved for compatibility; the UI no longer sends messages to it. Neither version had streaming, so no streaming transport was removed.

## Organization and reuse

| Previous location | Current location |
| --- | --- |
| `help.AiHelpController` | `ai.controller.AiHelpController` |
| `help.ChatService` implementation | `ai.service.ChatService` interface and `ai.service.impl.ChatServiceImpl` |
| `help.ChatPage`, `help.ChatMessage` | `ai.dto.ChatPage`, `ai.dto.ChatMessage` |
| `help.ChatPdfExporter` | `ai.service.impl.ChatPdfExporter` |
| `config.AiConfigClass.chatClient` | `ai.config.AiChatConfiguration.chatClient`; shared upload/topic executors stay in the original configuration |
| `extraction.BookPageAnalyzer` | `ai.service.impl.BookPageAnalyzer`, implementing `ai.service.BookPageAnalysisService` |
| `search.tool.BookSearchToolMetadata` | `ai.tools.BookSearchToolMetadata`; the shared search service reuses the same schema descriptions |

The existing `ai.controller.AiBookSupportController`, `ai.service.AiBookSupportService` and `ai.service.impl.AiBookSupportServiceImpl` are extended rather than replaced. New support DTOs live in `ai.dto`; retrieval and conversation interfaces in `ai.service`; implementations in `ai.service.impl`; callback adapters/registry in `ai.tools`; the shared token estimate in `ai.support`. Existing manual scanning already covers `com.book`, so moved beans remain discoverable.

Existing search/download/reader/metadata/spreadsheet/user/role/session services, repositories, tenant storage checks and `tools.ServiceToolAccess` stay shared. `upload.service.FileManagementService` extracts the existing file-management controller's SQL/policy so both controller and tools reuse one implementation. Shared extraction/storage orchestration remains under `extraction` and now depends on the analysis interface. No new dependency, provider client or separate vector pipeline was added; the existing Spring AI 2.1.0-M1/Ollama `ChatClient` is reused.

New implementation files are `BookRetrievalServiceImpl`, `SupportConversationServiceImpl`, `ToolConfirmationServiceImpl`, `SupportTaskStateService`, `ApplicationToolRegistry`, `ApplicationServiceTools`, `AiChatConfiguration`, `AiTokenBudget`, `SupportChatRequest`, `SupportChatResponse` and `ApplicationToolRequests`, plus the interfaces shown above and the support migration. Shared edits are limited to configuration/extraction wiring, the search metadata import, file-management extraction, endpoint authorization and optional authorized tenant filters on existing user/role tools.

Frontend changes are the AI Help API service/component/templates/styles and their tests, plus README links. One existing authentication-routing test now accepts one or two authenticated own-profile loads: the outgoing login shell's refresh is scheduling-dependent. It still verifies every bearer header, the rendered Home profile, a single capability request, bounded calls and no requests after logout; application behavior was not changed.

## Retrieval and orchestration

The original `bookRagPipeline` only registered download tools; it did not retrieve document context or use the installed vector-store dependency. The same pipeline now registers the applicable annotated service tools, including `searchBookContext`. The backend model chooses retrieval, an application operation or both, using the tool schemas and the existing `service_tool_call.st` prompt loaded as actual resource contents.

`BookRetrievalServiceImpl` reuses authorized catalog search to select candidates and the existing tenant-checked saved topic PDFs. PDFBox extracts actual text. Limits are three books, eight PDF sources, 32 inspected pages, 20 MiB per source, 12,000 characters per inspected page and six excerpts of at most 1,800 characters. Citations include actual book/topic IDs, titles and known physical PDF pages; unknown page positions remain null. Empty, irrelevant, unavailable and bounded searches are described honestly. This is lexical retrieval, not a claim of semantic vector indexing or exhaustive whole-library search. Scanned PDFs require readable text/OCR upstream.

Native tool calls use Spring AI's tool loop. Some local model responses describe calls as text. A bounded compatibility continuation accepts only complete provider-output JSON objects containing exactly `name` and object `arguments`, or arrays/adjacent objects of that exact shape. It passes them through the same registered-tool/schema/authorization/confirmation boundary; prose, extra fields and user text are not executable commands. Four continuation rounds and twelve callbacks per message terminate repeated tool requests. Prompt/history/task state and tool-result budgets limit context growth; older omitted history is not treated as known evidence.

Answers use returned excerpts and actual service results. Missing/invalid arguments produce input requests, failed services produce failure outcomes, and a model's fabricated COMPLETED claim cannot stand in for the selected tool's successful result. Raw PDF/base64 bytes never enter model context: binary operations return verified existing authenticated application URLs, fetched by the UI through its protected Blob transport.

See [AI_TOOL_INVENTORY.md](AI_TOOL_INVENTORY.md) for the complete tool/controller map and operation exclusions. Application operations include catalog search/read/download, book/topic metadata edits, file deletion/management, spreadsheet rows/exports, uploads/status, profiles/permissions, managed user creation/editing/activation/role assignment/deletion jobs, and role/catalog/member management. Credential/session/OIDC transport stays in the trusted forms; multipart upload needs a real file attachment; chat lifecycle stays in its direct UI controls. These excluded transports are not replaced with model-invented paths, credentials or recursive chat deletion tools.

## Authorization, confirmation and retries

Each callback restores only the server-captured identity, then repeats fresh session, active endpoint policy and service permission/scope checks. No tool accepts a caller identity. `SUPER_USER` keeps global file deletion and its own private AI chats; ADMIN remains tenant scoped. Retrieval and chats do not gain access to other tenants' documents or another user's history.

Mutations require a server-issued, five-minute, single-use review token bound to owner, tenant, page, revision, exact tool and canonical arguments. The model cannot issue or consume approval itself. The UI shows the full action JSON, Cancel first, and explicit Confirm. User/tenant deletion additionally obtains a fresh real service preview, displays its actual explanation/scope/affected count, and requires the exact separately typed phrase. Existing preview/version/grant ceilings and service validation are repeated at execution.

Durable `ai_support_turns` receipts prevent a retried UUID from rerunning a model or tool and reject changed payloads. Pending work in a page is serialized. Provider calls run outside page locks; each actual tool/receipt coordinates with Clean/Delete through current page ownership and revision. A late result cannot repopulate a cleaned conversation.

If a confirmed role change commits and invalidates its caller's session, a narrow server-only continuation saves a fixed committed-operation receipt and sign-in reminder, with no model/retrieved content. Normal operations still require fresh authorization. A crashed or interrupted pending request is deliberately not replayed automatically; the non-destructive recovery below closes it while keeping its history.

## Processing status and interrupted requests

An unfinished `ai_support_turns.response_json IS NULL` receipt used to block every later request in that chat revision indefinitely. Reload did not alter it. This can happen after process termination or a failure while saving the reply, even if a tool already performed a change.

`GET /api/ai-support/pages/{pageId}/processing` returns the owned page's current revision, processing flag, request UUID, start time, elapsed seconds and readable status. The UI checks this on page load and processing conflicts. Automatic checks are bounded to twenty checks at three-second intervals and use background-auth context; they do not refresh an unattended session. The current workspace immediately displays submitted messages, disables Send during the local HTTP request and uses a tiny yellow spinner beside the corresponding You label. A failed request clears that spinner, retains the message and permits another valid send. There is no processing banner or Stop/Cancel/End Conversation loading control; persisted status alone does not keep Send locked after a failed local request.

`POST /api/ai-support/pages/{pageId}/recover` takes `{revision}`. Under the same user/page transaction lock as tools, recovery saves a fixed FAILED/uncertain receipt for each pending request and advances the revision. It preserves messages, saved request IDs and all business data; no old operation runs again. The revision also advances when no receipt exists yet, fencing a delayed POST that had not claimed its row. Old replies, queued tool callbacks and confirmation tokens cannot cross that fence. An already-running tool transaction finishes before recovery obtains the lock, so recovery never claims to undo a change.

An unexpected exit from the orchestration also attempts to close only its own still-pending request in `finally`. If the database or fresh authentication is unavailable, the original error is retained. Healthy long requests are not automatically expired or replayed. After an externally changed revision, the UI drops stale retry UUIDs and late HTTP continuations, retains the current draft, and reloads saved messages. The recovery API remains compatible, but the current workspace does not expose a recovery/loading-cancellation button. Recovery is a logical response fence, not a promise that an already-running model or business action was physically canceled.

## Deployment

Keep the earlier authentication, document, deletion and persistent-chat migrations installed. Apply `src/main/resources/db/manual/20261128_ai_support_integration.sql` before the new POST endpoint: it creates the durable turn table and registers/maps GET/POST support-chat policies. It is additive and repeatable, assigns no user role and does not reactivate disabled endpoint policies. Existing owner and tenant deletion cascades include turn receipts through their chat/message foreign keys.

The later `src/main/resources/db/manual/20261128_ai_support_recovery.sql` registers the two private processing/recovery routes and maps the existing AI Help permissions. It changes no tables, receipts, messages, revisions, roles or users. Both routes require active endpoint registration, fresh authentication and exact owner/tenant checks, including for `SUPER_USER`. Load the updated backend and frontend builds to use their current behavior.

The recovery-route migration was applied to the configured local database on 28 November 2026. Its catalog backup/audit is `.local/db-backups/ai-support-recovery-20261128-180454-864/`. Both private mappings were verified; business rows, support receipts/pending counts, messages, revision sums and grants were unchanged. The configured database had no pending turns during the diagnostic/apply checks, so no existing request was forcibly closed and no private message content was inspected by the diagnostic helper.

This migration was applied to the configured **local MySQL database on 28 November 2026**. The catalog snapshot and before/after row counts are under `.local/db-backups/ai-support-integration-20261128-132157-002/`. Verification found the table, `model_state`, both indexes, two cascade foreign keys and two active private endpoint mappings. Counts across eleven existing user/tenant/document/chat tables and the permission/role-grant catalogs were unchanged. No service restart command was run. Other deployments still need the migration and updated backend/frontend build.

The existing `spring.ai.ollama.base-url` and model configuration are reused. Support context/output defaults are `app.ai.support.context-window=32768` and `app.ai.support.max-output-tokens=2048`; the output limit must be below the context size. Model availability and suitable resources remain deployment prerequisites. No credentials, production account changes or real file deletions are needed for the isolated verification fixtures.

## Verification

Backend fixtures cover real HTTP security, private H2 conversation persistence, native and textual tool orchestration, document/read/mixed requests, missing/invalid input, authorization/provider/service failures, task continuity, confirmation/retry idempotency, source extraction and safe post-mutation receipts. The full real catalog has 51 unique tool definitions and fits the default simple-request context budget. Frontend checks cover the actual authenticated POST contract, history/replies, full/typed action review and protected artifact downloads.

Initial integration verification:

- Full backend `verify`: **890 tests run, zero failures/errors, nine existing optional skips**, plus successful executable-JAR packaging (`target/ai-support-verified-build.log`). The schema-count assertions include the new 23rd support-turn table.
- After the final completed/cleared task-state refinement, a focused `verify` passed **43 tests**, including **24 HTTP integration cases**, and rebuilt the final executable JAR (`target/ai-support-final-conversation-verify.log`). Completed actions retain a completed snapshot; a cleared latest snapshot cannot revive an older pending action. The final archive contains relocated AI classes and the real prompt, with no superseded class copies.
- Final Angular suite: **333/333 tests across 52 files** with two workers; AI-focused checks **26/26**. The production build passed. Existing CSS warning budgets remain AI Help 4.56 kB and reader 7.74 kB, below the 8 kB error limits. Logs: frontend `tmp/ai-support-final-full.log`, `tmp/ai-support-final-confirmation-tests.log`, `tmp/ai-support-final-production-build.log`.
- Both repositories' whitespace checks pass. No real user/account/file mutation was executed for test purposes.

The subsequent processing/recovery fix passed **87 backend tests with zero failures/errors/skips** and rebuilt the executable JAR (`target/ai-chat-recovery-verified-build.log`). This includes 28 real-security HTTP cases, eleven recovery cases, private ownership even for super users, revoked sessions/CSRF/disabled policies, retained history, uncertain outcomes, same-UUID replay denial, transaction rollback, in-flight writes, queued POSTs that had not claimed a receipt, and stale reply/tool/confirmation fences. Final Angular verification passed **344/344 tests across 52 files**, including 37 AI cases, and the production build passed (`tmp/pending-chat-ui-full-verified.log`, `tmp/pending-chat-ui-build-verified.log`). Background status checks do not renew idle authentication; late old HTTP completions cannot clear a newer send or retry UUID. Browser interaction and the user's actual running IDE session were not controlled; restart/load the updated builds to use recovery.

Live local `qwen2.5-coder:7b` checks through the actual `bookRagPipeline`, registry and PDF retrieval passed document, profile and mixed requests. A newly generated synthetic Zephyr PDF supplied the actual page-one evidence; returned answers correctly reported three replicas and a quorum of two. The profile tool returned synthetic profile data. These live checks stubbed identity/access/conversation dependencies and touched no application user data; the HTTP fixtures separately test real authentication and private persistence. Early native-only probes returned tool descriptions without execution; the strict guarded continuation corrected that model/template behavior. Logs are under ignored `target/live-ai-support-pipeline-smoke.log`.

Production mail/SSO, real account/file mutations, live browser interaction and a running application HTTP flow using the full production catalog were not exercised. The live provider checks use synthetic dependencies; they are not a production deployment claim. Lexical retrieval limits, tokenizer estimates and model-dependent answer quality remain applicable.

The 29 November workspace/cleanup increment subsequently passed full backend `verify` (**919 tests, zero failures/errors, ten skips**, executable JAR packaged), **347 Angular tests across 52 files**, and the production frontend build. It changes the chat presentation/reconciliation and existing inline rename flow without adding AI operations or API contracts. The [workspace and cleanup report](PERSISTENT_CHATS_AND_VIEWERS.md#29-november-2026-workspace-and-cleanup-files) lists the exact files, current behavior, build warnings and browser/symbolic-link verification limits.
