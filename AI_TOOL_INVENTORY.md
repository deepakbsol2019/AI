# Retained application service tools

The global assistant replacement exposes only the five registered actions in [GLOBAL_ASSISTANT.md](GLOBAL_ASSISTANT.md). It does not automatically register the broader service-tool catalog below.

All 51 existing service `@Tool` methods, names, descriptions and argument metadata are preserved for independent service clients and future assistant/RAG integrations. Shared business services and their supporting user, permission, document, spreadsheet and deletion-job data remain in place. No new retrieval or ingestion pipeline is introduced.

## Relocated shared code

| Previous location | Current location |
| --- | --- |
| `com.book.ai.tools.ApplicationServiceTools` | `com.book.tools.ApplicationServiceTools` |
| `com.book.ai.dto.ApplicationToolRequests` | `com.book.tools.dto.ApplicationToolRequests` |
| `com.book.ai.tools.BookSearchToolMetadata` | `com.book.search.tool.BookSearchToolMetadata` |
| `com.book.ai.service.BookRetrievalService`, `impl.BookRetrievalServiceImpl` | `com.book.retrieval.BookRetrievalService`, `BookRetrievalServiceImpl` |
| `com.book.ai.service.BookPageAnalysisService`, `impl.BookPageAnalyzer` | `com.book.extraction.BookPageAnalysisService`, `BookPageAnalyzer` |

Upload extraction retains its model boundary, prompts and behavior. `ExtractionChatConfiguration` retains the restricted-keyword safeguard and omits response/prompt logging. The existing upload/thread executors in `AiConfigClass` are shared upload infrastructure and remain required.

## Preserved tool catalog

| Service group | Tool names |
| --- | --- |
| Search and saved PDF evidence | `searchBooks`, `searchBookContext` |
| PDF download/read | Existing annotated download/read methods on `DownloadServiceImpl` and `BookReaderService` |
| Book/topic metadata | `updateBookMetadata`, `updateTopicMetadata` |
| Uploaded-file deletion | `deletePdf`, `deleteSpreadsheet`, `deleteUpload` |
| Spreadsheet views | Existing annotated file/sheet/row tools on `SpreadsheetReadService` |
| Upload status | `inspectUploadStatus` |
| Profile, permissions and management inspection | `currentProfile`, `currentPermissions`, `findUsers`, `inspectUserAccess`, `inspectRoles`, `inspectPermissionCatalog`, `currentManagementCapabilities` |
| Upload/file adapters | `myUploadHistory`, `fileDeletionCapabilities`, `manageableUploads`, `manageableUploadStatus`, `openWholeBook`, `downloadSpreadsheetFile`, `spreadsheetDataExport` |
| User creation/editing/roles | `userCreationOptions`, `userCreationTenants`, `createManagedUser`, `updateManagedUser`, `activateManagedUser`, `assignableUserRoles`, `assignManagedUserRoles` |
| User deletion | `previewManagedUserDeletion`, `softDeleteManagedUser`, `hardDeleteManagedUser`, `userDeletionJobs`, `inspectUserDeletionJob`, `retryUserDeletion` |
| Role adapters | `roleOrganizations`, `getApplicationRole`, `createApplicationRole`, `updateApplicationRole`, `assignApplicationRole`, `removeApplicationRole` |

The executable preservation test enumerates the complete set through Spring AI's actual method callback/schema generator and checks 51 unique named definitions with object input schemas. Existing direct service/security tests continue to verify underlying operations.

## Authorization and future callers

`ServiceToolAccess` validates the server-established principal/session and current endpoint policy. Services continue to enforce their tenant, uploader/resource, role, version and domain constraints. No tool argument supplies trusted caller identity. Existing confirmations required by user-deletion preview/phrase contracts remain required.

Retaining a tool annotation does not grant the new assistant permission to execute it. A future integration must register its own validated action binding and honor the tool metadata and domain safeguards. The removed legacy chat confirmation/dispatch wrapper is not a security boundary for future consumers.

Credentials, password/MFA values and uploads remain in their existing authenticated forms/transports. The new assistant does not expose credential, grant-management, arbitrary-code/SQL or file-upload handlers. Its model/action administration is protected by the existing reserved Super Admin identity and explicit assistant management permission.
