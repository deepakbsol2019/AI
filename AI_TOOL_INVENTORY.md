# Application operations available to AI support

The application uses its existing lowercase Java package `com.book.ai`. AI-specific adapters live in `com.book.ai.tools.ApplicationServiceTools`; shared application services remain in their original packages. `com.book.ai.dto.ApplicationToolRequests` adds tool-schema annotations for optional creation fields and converts to the existing shared service DTOs without duplicating validation or business logic. Tools call services directly, never internal HTTP endpoints. Each application adapter repeats the exact endpoint's `ServiceToolAccess.require(method, path)` check, which validates the server-established principal/session and current endpoint policy before invoking the existing service. Tenant selection is subject to the service's existing authorization; no model argument supplies the caller identity.

## Reused annotated application tools

| Existing tool names | Existing service | Controller operations covered |
| --- | --- | --- |
| `searchBooks` | `search.service.impl.SearchServiceImpl` | `GET /api/search/books`; existing explicit/broad criteria and pagination. |
| `downloadBook`, `downloadTopics` | `download.service.impl.DownloadServiceImpl` | `GET /api/download/book-download`, `/api/download/book-topic-download`; validated PDF assembly. |
| `readBookTopics` | `download.service.BookReaderService` | `GET /api/read/topics`; verified source-order topic reading. |
| `updateBookMetadata`, `updateTopicMetadata` | `metadata.service.BookMetadataService` | `PATCH /api/books/{bookId}/metadata`, `/api/books/{bookId}/topics/{topicId}/metadata`; one editable field, existing locks and validation. |
| `deletePdf`, `deleteSpreadsheet`, `deleteUpload` | `upload.service.UploadedFileDeletionService` | `DELETE /api/books/{bookId}`, `/api/spreadsheets/{fileId}`, `/api/uploads/{uploadId}`; current SUPER_USER/ADMIN/uploader scope and retryable cleanup. |
| `listSpreadsheets`, `inspectSpreadsheet`, `readSpreadsheetRows` | `spreadsheet.api.SpreadsheetReadService` | `GET /api/spreadsheets`, `/api/spreadsheets/{fileId}`, `/api/spreadsheets/{fileId}/sheets/{sheetId}/rows`; bounded data with column positions retained. |
| `inspectUploadStatus` | `upload.service.BookUploadStatusService` | `GET /api/upload-status/{bookUploadId}`; processing status without raw exception/path details. |
| `currentProfile`, `currentPermissions` | `user.service.OwnProfileService` | Authenticated profile/permission views; overlaps the basic `GET /api/user/profile` profile operation without a duplicate tool. |
| `findUsers`, `inspectUserAccess` | `user.service.UserManagementService` | User listing and details; existing management authorization and target scope. `findUsers` accepts the API's optional authorized tenant filter. |
| `inspectRoles`, `inspectPermissionCatalog` | `user.service.RoleManagementService` | Role listing and permission catalog, including optional authorized tenant selection; existing role-view authorization and grant ceilings. |
| `currentManagementCapabilities` | `user.service.TenantUserCreationService` | `GET /api/user/users/capabilities`. |
| `currentSessionStatus` | `user.service.SessionService` | Safe authenticated session diagnostics; no session secret returned. |
| `currentMfaStatus` | `user.service.MfaService` | Existing signed-in factor status without factor/recovery secrets. |
| `loginGuidance` | `user.service.PasswordService` | Existing password/login guidance without testing supplied credentials or sending reset mail. |
| `credentialDeliveryReadiness` | `user.service.CredentialMailService` | Configuration readiness only; no SMTP settings or email transmission. |

Existing binary tools are registered through the support orchestration's safe result handling; the model must receive an authenticated application URL and metadata instead of raw PDF/base64 bytes. A returned URL still requires the caller's normal authenticated API request.

## Added service adapters

| Tool names | Existing API operations and reused service |
| --- | --- |
| `myUploadHistory` | `GET /api/my-uploads` -> `BookUploadStatusService.history`; returns receipt metadata without stored raw failure messages. |
| `fileDeletionCapabilities` | `GET /api/files/delete-capabilities` -> shared `FileManagementService.capabilities`. |
| `manageableUploads`, `manageableUploadStatus` | `GET /api/files/manage`, `/api/files/manage/{uploadId}` -> shared `FileManagementService`; model-facing receipts omit internal exception details. |
| `openWholeBook` | `GET /api/read/book` -> `DownloadService.downloadBook`; validates the PDF and returns the inline reader URL. |
| `downloadSpreadsheetFile` | `GET /api/spreadsheets/{fileId}/download` or `/api/spreadsheets/{fileId}/sheets/{sheetId}/download` -> `SpreadsheetReadService.download`; returns the validated binary's filename/content type/length and authenticated URL. |
| `spreadsheetDataExport` | `GET /api/internal/spreadsheets/{fileId}/sheets/{sheetId}/data` -> `SpreadsheetReadService.data`; validates file/sheet ownership before offering the existing stream URL. `READY_TO_STREAM` means a prepared link, not a completed export. Use bounded row tools for model analysis. |
| `userCreationOptions`, `userCreationTenants` | `GET /api/user/users/create-options`, `/api/user/users/create-tenants` -> `TenantUserCreationService`; existing tenant and assignment ceilings. |
| `createManagedUser` | `POST /api/user/users` -> `TenantUserCreationService.create`; confirmed user creation/invitation. Model-facing result contains only created user ID and status. |
| `updateManagedUser`, `activateManagedUser` | `PUT /api/user/users/{id}`, `POST /api/user/users/{id}/activate` -> `UserManagementService`; unchanged optimistic versions, tenant-resumption choice and protected-account rules. |
| `assignableUserRoles`, `assignManagedUserRoles` | `GET /api/user/users/{id}/assignable-roles`, `PUT /api/user/users/{id}/roles` -> `UserManagementService`; exact complete role list and existing SUPER_USER restriction. |
| `previewManagedUserDeletion`, `softDeleteManagedUser`, `hardDeleteManagedUser` | `GET /api/user/users/{id}/deletion-preview`, `POST /api/user/users/{id}/soft-delete`, `/hard-delete` -> `UserManagementService`/`UserDeletionService`; preserve actual scope, affected count, current version and user-supplied confirmation phrase. |
| `userDeletionJobs`, `inspectUserDeletionJob`, `retryUserDeletion` | `GET /api/user/users/jobs`, `/jobs/{id}`, `POST /jobs/{id}/retry` -> `UserDeletionService`; returns actual job state, without internal exception text. Pending/queued work is never described as completed deletion. |
| `roleOrganizations`, `getApplicationRole` | `GET /api/user/roles/organizations`, `/api/user/roles/{id}` -> `RoleManagementService`; authorized organization selection and role detail. |
| `createApplicationRole`, `updateApplicationRole` | `POST /api/user/roles`, `PUT /api/user/roles/{id}` -> `RoleManagementService`; reuse existing name, prerequisite, grant-ceiling and optimistic-version validation. |
| `assignApplicationRole`, `removeApplicationRole` | `PUT`/`DELETE /api/user/roles/{id}/members/{membershipId}` -> `RoleManagementService.assign`; membership ID is distinct from user ID and must come from authorized existing data or the user. |

`FileManagementService` is an extraction of the existing controller's SQL and policy logic. `FileDeletionCapabilitiesController` delegates to it and retains its existing URLs, response fields and `ManagedPage` response type; no duplicate management policy or internal controller invocation was introduced.

## Confirmation and missing arguments

Read tools do not mutate application data. The support orchestration wraps mutating callbacks with server-issued confirmation for the exact tool arguments. New mutating method/tool names are:

`createManagedUser`, `updateManagedUser`, `activateManagedUser`, `assignManagedUserRoles`, `softDeleteManagedUser`, `hardDeleteManagedUser`, `retryUserDeletion`, `createApplicationRole`, `updateApplicationRole`, `assignApplicationRole`, `removeApplicationRole`.

Existing mutations also require that boundary: `updateBookMetadata`, `updateTopicMetadata`, `deletePdf`, `deleteSpreadsheet`, `deleteUpload`. A model's argument such as `confirmed: true`, or its own natural-language claim of consent, is not confirmation. User-deletion tools additionally require the original application's preview/phrase/version contract; orchestration confirmation does not bypass it. Role changes can invalidate current authorization fingerprints and may require signing in again before continuing.

When a confirmed mutation commits and invalidates its own request's session, the internal `completeAfterConfirmedMutation` continuation records a fixed completion receipt and sign-in reminder. It checks the still-matching server security/tenant identity, private page ownership, current revision, original request fingerprint and saved user-message identity. It accepts actual tool statuses only, replaces arbitrary summaries with fixed text, and stores no model/retrieval context or artifacts. It is neither an API nor a model tool; ordinary chat operations retain fresh session validation. Receipt/message persistence is atomic and repeat completion is idempotent.

Required IDs, account data, role/permission selections and confirmation phrases must never be guessed. Schemas describe required fields; adapters reject absent payloads and non-positive IDs, and existing services validate real targets, scoped permissions, input values and current versions. The orchestrator must turn missing-input failures into a request for the missing details, and report execution failures without inventing success.

## Operations intentionally handled outside model tools

| Operation | Specific reason and existing route |
| --- | --- |
| PDF/CSV/XLSX upload | `POST /api/upload-file` requires an actual multipart file and runs content/size/format validation. The current chat contract has no attachment transport. A model must not invent filesystem paths or read arbitrary server-local files as uploads; use the existing Upload UI. Upload history/status and subsequent operations are available as tools. |
| Login, registration, password setup/reset/forgot, MFA verification | Credential/token entry and issuance stay in `/api/user/auth/*` forms and controllers. Passing passwords, setup/reset tokens or factor values through prompts/tool logs would expose secrets and duplicate the trusted auth flow. Guidance and safe readiness/status are available through existing tools. |
| Refresh, logout, CSRF token and authenticated `/me` transport | These endpoints issue/consume browser cookies, bearer credentials or CSRF values. They remain in the existing authenticated frontend transport; safe own-profile and session tools cover support inspection without revealing tokens. |
| Google/organization OIDC initiation/callback/enrollment | Redirect/session-bound provider transport under `/api/user/auth/oidc` and OAuth callbacks requires a real browser and may contain enrollment credentials. Existing sign-in UI preserves state/nonce/cookie rules. |
| Chat-page creation, selection, rename, Clean/Delete and PDF export | The chat UI invokes the existing private `/api/ai-help/pages*` and selection routes directly. These conversation-lifecycle controls remain available in the chat UI; they are not recursively exposed as model tools that could erase or replace the active tool execution context. |
| Browser layout, page-turn animation, theme/zoom and client navigation | Client-side presentation operations have no application controller/service mutation to execute. The existing UI controls remain responsible. |

These exclusions do not add routes, bypass endpoint policy or broaden scopes. All application business operations with a compatible server-side text/ID contract are represented above. Retrieval uses existing local PDFs and the configured local Ollama provider; external credentials are needed only for separately configured providers, mail and SSO. Actual production mail/SSO and real account/file mutations are outside the synthetic verification fixtures.
