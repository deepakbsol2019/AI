# CSV / Excel uploads, previews and downloads

The later [document table and directory update](DOCUMENT_TABLE_LAYOUT.md) supersedes this guide's original physical table names and storage examples. Current tables are `spreadsheet_file_details`, `spreadsheet_sheet_details`, `spreadsheet_sheet_rows`, and the shared receipt table is `pdf_file_status`. New files use `<root>/<tenant>/<type>/<user>/<book-base>/<stored-file>`; legacy locators remain readable. Apply the terminal naming migration after the migrations described here.

This implements the latest specification (`82730435-e211-4669-bf3a-2702d012e7dd`). It replaces the earlier proposed multiple-sheet merge/download request. The user confirmed **PDF** as Home's initial tab. There is no outstanding initial-tab choice.

## Behavior

Upload Document still posts multipart `file` to `/api/upload-file`. Existing PDF processing/downloads and persisted PDF paths remain unchanged. CSV, XLSX and XLS route to a separate spreadsheet coordinator after actual content validation. The existing generic receipt remains the only lifecycle: acceptance is PENDING/background work; COMPLETED requires the original object, every sheet artifact and every acknowledged row batch to succeed. Browser receipt polling and My Uploads retain their existing tenant-plus-uploader privacy checks.

The spreadsheet library is shared within the authenticated tenant under existing library VIEW/DOWNLOAD permissions. File/sheet IDs never authorize another tenant. Server context supplies tenant and uploader; multipart identity parameters are ignored. The new file ID is independently generated and linked to the existing `book_upload_id` through `upload_id`.

Home has **PDF** and **CSV / XLSX** tabs. Selected is gray and remains enabled; unselected is blue. `INITIAL_DOCUMENT_TYPE` in UI `features/books/models/document-type.config.ts` is the single initial setting. Initial load requests only PDF data; switching requests the matching backend, preserves the common search text, resets pagination and cancels obsolete responses. PDF headings/actions remain unchanged. Spreadsheet filename search runs against spreadsheet metadata, not PDF records or row payloads.

Spreadsheet columns are File Name, Uploaded By (resolved display name), Uploaded At (existing viewer-local timezone formatting) and Actions. The three top-level actions are **Download File**, **View File**, and **View Sheet**. View File opens a table viewer, initially on the first ordered sheet, with a sheet selector for workbooks. CSV has no unnecessary selector. View Sheet opens a topic-style ordered sheet list, each with View and Download. Table previews fetch at most 100 rows at a time. The separate **View JSON data** popup retrieves every stored row through authenticated JSON APIs, independently of table pagination.

## Full-page spreadsheet reading

**Full Page** opens a temporary, viewport-filling reading presentation over the existing spreadsheet table. It uses the PDF reader's blue cover, paper background, facing-page spacing and compact footer layout. Only **Previous**, **Next**, the position indicator, **Single Page / Double Page** and **Exit** remain visible. Application chrome and the floating assistant are covered or hidden while reading. Wide tables keep readable column widths and horizontal scrolling; long content scrolls within its page instead of hiding columns or reducing every cell to an unreadable size.

Every entry starts on a cover in either mode. The cover shows the actual document filename followed by the included sheet names in original sheet order. File entry reads every workbook sheet, even if the table preview currently selects another sheet. A specific-sheet entry includes only that actual sheet. CSV uses its stored filename and worksheet metadata. Empty sheets are identified on the cover and add no invented data pages; an entirely empty selection shows an explicit empty state.

Data pages contain exactly **15 records**, except a sheet's final remainder page. Headers do not count as records and repeat with the sheet name on every page. Data comes from the existing authenticated full-file/full-sheet stored-data API, independently of the table's 100-row preview. Sheets remain ordered and never share one logical page. Source record order, strings, leading zeros, nulls and all columns remain intact. Incomplete or mismatched responses produce an error instead of a partial invented document.

Single Page advances one logical page at a time; Previous from its first data page returns to the cover. Double Page advances by non-overlapping spreads, with up to 15 records on each side and a single unpaired final page. Mode switching retains the current logical page. If switching to double at an even page, spread alignment preserves that page as the left page; backward navigation can show page 1 alone before returning to the cover. Initial double-mode reading from the cover starts with pages 1 and 2.

**Exit** closes only reading mode. The same table instance, file/sheet selection, row page, filters, scrolling and opener remain available. **Full Page** no longer navigates away from Home. Existing `/spreadsheets/<fileId>/view` links initially enter reading mode; Exit reveals their underlying table, and Full Page can reopen the reader. Their `sheet`, `row` and optional `jsonScope=file|sheet` parameters still restore the intended table and document scope. The **View JSON data** popup is a separate action available from that restored view.

### Reading verification

Verified on 29 November 2026:

| Check | Result |
| --- | --- |
| Focused reader/model/entry-point and JSON regression suite | **82/82 passed**, including CSV, XLS/XLSX, workbook/selected-sheet scope, 31 records as 15/15/1, double spreads, cover/Previous/Next, mode alignment, wide tables, empty sheets and Exit state restoration. |
| Full Angular suite | **429/429 passed across 59 files**. Existing PDF and separate JSON-popup tests remain in the suite. |
| Production build | Passed; **459.05 kB initial / 99.20 kB estimated transfer**, below the unchanged 500 kB initial warning budget. Only the existing PDF reader CSS warning remains (7.74 kB, below its 8 kB error threshold). |
| Repository whitespace | Passed. |

Changes: new `books/components/spreadsheet-reader/spreadsheet-reader.component.ts`, `.html`, `.css`, `.spec.ts`; new `books/models/spreadsheet-reader.ts` and `.spec.ts`; integration in `books/components/spreadsheet-view/spreadsheet-view.component.ts`, `.html`, `.spec.ts` and `spreadsheet-page.component.ts`; new `spreadsheet-reading.integration.spec.ts`; updated `spreadsheet-json-entrypoints.integration.spec.ts`; `src/styles.css` for immersive assistant visibility; this guide. Backend APIs and authentication are reused.

Logs: UI `tmp/spreadsheet-reading-focused-tests.log`, `tmp/spreadsheet-reading-full-tests.log` and `tmp/spreadsheet-reading-production-build.log`. The tests use HTTP/native-dialog doubles. Live browser inspection was not performed: automatic approval review rejected reading an existing browser window because it could expose unrelated private content.

Manual acceptance:

1. Open a CSV with 31 records. From the cover, use Single Page to read 15, 15 and 1 records; return through Previous to the cover. Double Page should show 30 records, then the final record once.
2. Read a complete multi-sheet XLS/XLSX workbook. Check the ordered cover names, complete data beyond preview pagination, repeated headers, sheet boundaries and independent scrollable wide tables.
3. Open one worksheet from **View Sheet**, then Full Page. Confirm the cover and all data pages include only that sheet.
4. Switch modes on a middle page and at an odd final page. Confirm the current page stays visible and subsequent spreads neither skip nor duplicate records.
5. Before reading, change the selected preview sheet and row page, apply a Home filter and scroll the table. Exit after reading, while loading, or after an API error. Confirm the same table state returns, then check the separate JSON popup still works.
6. Check header-only CSV/Excel sheets, an empty workbook response, API errors/retry, authentication changes and a late response after Exit.

## Persistence and batching

The additive MySQL migration creates exactly three business tables:

- `upload_file_excel_sheet_csv`: generated Long `file_id`, existing `upload_id`, tenant, original filename/locator, sheet count, UTC `uploaded_at` and authenticated `created_by`.
- `upload_sheet_csv_xlsx`: generated Long `sheet_id`, parent file, 1-based sheet index, name, source header row 1, JSON header, counts, standalone locator and UTC/uploader audit values.
- `upload_sheet_rows_csv_xlsx`: generated payload ID, matching file/sheet parent, original source `row_number` and one JSON cell map per data row. Composite foreign keys prevent mismatched file/sheet ownership; `(sheet_id,row_number)` is unique.

All required columns are NOT NULL. Empty locator strings are technical PROCESSING reservations only; publication requires populated locators. `canonical_name` and `original_format` are technical file columns. `original_upload_path` is necessary because the existing generic receipt has no original-file locator. `created_by` intentionally has no account FK so the established account-only deletion flow can preserve tenant content. Tenant purge deletes these children before their generic receipts.

Header and each payload are ordered `Map<String,String>` objects with `column_1`, `column_2`, etc. Duplicate labels cannot overwrite cells; blank header positions are rejected. Header width is fixed by the first row, and extra data fields fail validation. Missing/empty data cells are null in their original positions; populated values are strings. MySQL JSON property iteration is normalized back to numeric column order before returning maps. Source positions are separate from generated payload IDs.

Logical batches contain at most **500 data rows per sheet**, reduced for very wide sheets to bound buffered cells, with an unpadded remainder. The detached DTO holds immutable positional maps and source positions. One parser thread owns the workbook; workers receive only detached values and explicit tenant/uploader/file/sheet IDs. The source is validated once before reservation and rows are temporarily spooled to disk; reading validated spools for persistence does not reparse the source. JDBC `batchUpdate` performs real batch INSERTs despite generated IDs. Each worker calls a separate transactional bean; parent metadata commits before dispatch, and no outer transaction waits for workers.

Defaults: two row workers, queue capacity four, at most six pending batch handles per upload, with caller-runs backpressure that rejects shutdown submissions. Existing upload coordinators use their bounded executor. Properties `app.spreadsheet.batch-pool-size` (1–4) and `app.spreadsheet.batch-queue-capacity` (1–32) can be configured alongside the deployment's DB pool. No threshold switches or one-thread-per-row behavior is used.

On failure, queued work is stopped and running transactions quiesce before compensation. Only tracked objects/rows from that attempt are removed; the generic FAILED receipt remains. Successful cleanup releases the name reservation for retry. Failed object cleanup retains quarantined metadata/reservation and logs upload/file/object identifiers for administrator cleanup; it never publishes partial data as completed. The existing executor is not a new durable restart/resubmission queue.

## Explicit defaults and format limits

- **Duplicates:** the project already defines tenant-scoped case/trim-insensitive file/book names. Spreadsheet reservations apply that policy to the original filename's base name, backed by a unique tenant/canonical-name index. A same-name CSV/XLSX conflicts within one tenant; another tenant may upload it independently. This is not a new SHA-256/content-dedup policy. Failed compensated attempts release their reservation.
- **CSV:** strict UTF-8, optional UTF-8 BOM, RFC4180 comma delimiter, quoted fields and embedded newlines. Source row numbers count logical records. Decoded populated text is preserved; empty fields are null. Every parsed record after the header is data, including blank records. More fields than the header, including trailing empty fields, fail with row/count information. Empty/blank-header or malformed CSV is rejected; header-only CSV is valid. CSV has one logical sheet named `Sheet1`.
- **Excel:** every sheet, including hidden sheets, is validated in original order and must have a nonblank label at each header position. Header-only sheets are valid; empty sheets are rejected. Width ends at the last header value/formula, ignoring formatting-only cells. Data values or formulas beyond that width fail using their column indexes; styled empty extra cells are ignored. Formatted text uses POI DataFormatter with `Locale.US`, saved cell formats and cached formula results; no formula evaluator, macro or external-link execution is used. Leading zeros present in text/number formats survive; zeros already absent from a numeric source cannot be invented. Excel still uses the bounded in-memory POI workbook model for style-preserving sheet artifacts.
- **Standalone Excel:** both XLS and XLSX inputs produce **XLSX** sheet artifacts, with truthful filenames/media types. Source cell types, common styles/fonts/colors, widths, merged regions, hidden rows/columns and date windowing are preserved. Unqualified local formulas are retained when supported, with saved caches. Qualified references (including qualified self-references), external references and workbook-name formulas become their explicit cached literals so the standalone file does not have broken dependencies. Missing saved XLSX formula results are rejected. Whole originals preserve their exact bytes, including features not copied to standalone sheets.
- Standalone extraction does not promise perfect drawings/charts, macros, workbook names, rich-text runs or every advanced Excel feature. Original-file download retains these original bytes. Table previews show saved cell/header values, not a full Excel editing/chart-rendering application.
- Uploads are bounded at 100 MiB. Inputs are temp-file-backed; one POI workbook model remains in memory, with XLSX expansion capped at 256 MiB total, 64 MiB per entry and 10,000 ZIP parts. SXSSF's 100-row output window is a writer-memory setting, not the required 500-row ingestion batch size. No all-workbook JSON list or all-sheet byte-array collection is accumulated. Binary endpoints retain the existing byte-array response convention and its final allocation, with a 100 MiB object-read bound.

## Storage

The configured existing upload root and TenantStoragePaths confinement are reused. New spreadsheet objects use generated identity segments:

```text
<existingRoot>/<tenantId>/spreadsheets/<fileId>/original/<safeOriginalFilename>
<existingRoot>/<tenantId>/spreadsheets/<fileId>/<sheetId>/<originalBase>_<sheetName>.xlsx
```

Each returned locator is persisted verbatim. Exclusive object creation and a technical leaf suffix prevent overwrites; display/source names remain in metadata. CSV's logical sheet reuses its original object, and cleanup deduplicates that locator. No legacy PDF object is moved or reconstructed with a new path rule. Whole-file download reads the preserved original bytes. Individual sheet download reads the persisted standalone locator and never reopens/re-extracts the original workbook.

## API examples

Browser APIs use the existing bearer/session authorization and library permissions:

| Method / path | Result |
| --- | --- |
| POST `/api/upload-file` (multipart `file`) | Existing upload receipt plus `fileId`/`sheetCount` for spreadsheets; `Location: /api/upload-status/<uploadId>`. |
| GET `/api/spreadsheets?search=Report&page=0&size=20` | Completed tenant files, resolved uploader names, counts and pagination. |
| GET `/api/spreadsheets/12` | File metadata and ordered sheets/header/count metadata, without every row payload. |
| GET `/api/spreadsheets/12/sheets/35/rows?page=0&size=100` | Bounded preview `{rows,rowNumbers,number,size,totalElements,totalPages}`. |
| GET `/api/spreadsheets/12/data` | Complete stored file JSON: file metadata and `sheets`, containing every ordered worksheet's full JSON. Uses normal user bearer/session authentication and `BOOKS.VIEW`. |
| GET `/api/spreadsheets/12/sheets/35/data` | Complete stored JSON for that sheet, using the same existing sheet JSON structure as the service route. Uses normal user bearer/session authentication and `BOOKS.VIEW`. |
| GET `/api/spreadsheets/12/download` | Exact original bytes and safe original attachment filename/media type. |
| GET `/api/spreadsheets/12/sheets/35/download` | Stored standalone sheet bytes and derived filename/media type. |

The shared spreadsheet viewer provides **View JSON data** independently of reading mode. Direct file entry and the worksheet-list entry show the complete file, including every Excel sheet. Choosing a specific sheet from the list or opening a direct `?sheet=<id>` link shows only that sheet's JSON. Changing the preview's sheet selector after direct file entry does not narrow the file JSON scope. Full Page retains that scope in place; existing routed links also accept `jsonScope=file|sheet` alongside the selected sheet and row page. Exit the immersive reader to use the JSON popup on the underlying table.

The JSON popup uses the existing native-dialog, button, scroll-lock and authentication patterns. It keeps the underlying spreadsheet mounted, displays the actual file/sheet name, and provides a visible **Close** button, loading, no-data and error states, plus a scrollable JSON area. Closing JSON does not close the spreadsheet, change its filters/selection/pagination, navigate or refetch the preview. Requests are cancelled/invalidated on popup close, changed context, authentication reset and destruction; late responses cannot reopen a closed popup or replace another selection. Concurrent duplicate requests are blocked.

JSON comes from the backend's stored row cursor, never from table cells or the current preview page. The frontend requests the response as text and pretty-prints its JSON tokens, retaining the server's nested structure, string/null values and numeric precision. Empty sheets retain their metadata/header and empty rows, with a visible no-data status. No multiple-sheet selection/merge behavior is introduced.

Service API: GET `/api/internal/spreadsheets/12/sheets/35/data` streams one JSON response from ordered database rows in 500-row cursor reads, including all retained rows:

```json
{"fileId":12,"fileName":"Report.xlsx","sheetCount":2,"sheetId":35,"sheetIndex":1,"sheetName":"January","columnCount":1,"dataRowCount":1,"uploadedAt":"2026-11-26T12:00:00Z","createdBy":11,"header":{"column_1":"Employee ID"},"rows":[{"rowNumber":2,"payload":{"column_1":"0012"}}]}
```

Internal paths, tenant IDs and signed URLs are not exposed. IDs/counts/source positions are numeric metadata; cell maps contain strings or null. A missing legacy original locator returns an explicit conflict; missing/inaccessible stored objects use the existing not-found conventions. See [AI_HELP_AND_FILES.md](AI_HELP_AND_FILES.md) for ID-scoped deletion routes and retry behavior.

### Service authentication configuration

The application previously had only browser-session-bound access tokens. The internal route now has an independent stateless RS256 JWT chain, using the existing Spring Security resource-server dependency. It validates signature, issuer, audience, expiry/not-before/issued-at, `spreadsheets.read` scope and a configured service-client-to-tenant grant. An optional token `tid` must match that grant; request/body tenant values do not grant access. Browser session IDs/cookies/CSRF are not required. Tenant status/deletion locks are checked. Configuration is intentionally fail-closed until the actual service issuer/client grant is supplied:

```properties
# Configure in application.properties or deployment configuration; example values only.
app.spreadsheet-service.issuer=https://identity.example/issuer
app.spreadsheet-service.jwk-set-uri=https://identity.example/issuer/jwks
app.spreadsheet-service.audience=book-spreadsheets-api
app.spreadsheet-service.client-tenants=reporting-service=42,another-service=77
```

The token must contain the configured `client_id` (or `azp`) and scope. HTTPS is required for issuer/JWKS except local loopback development. No service credential or client tenant grant was invented for the user's deployment. Until configured, the internal endpoint returns 503 rather than accepting unauthenticated/browser credentials. This follows [Spring Security JWT resource-server validation](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html).

## Migration and validation

Apply `20261126_spreadsheets.sql` then `20261126_spreadsheet_endpoints.sql` after existing migrations, with a backup and no active uploads/deletion jobs. MySQL DDL is not transactional. Those scripts are rerunnable; no existing objects, accounts, grants or library content are renamed or backfilled. For the JSON popup, apply the additive `20261129_spreadsheet_json_endpoints.sql` migration, which registers the two normal browser JSON routes against the existing `BOOKS.VIEW` permission. It creates no business tables or new user/role grants and does not change the internal service-token chain.

### JSON popup implementation and verification

The JSON popup follow-up was verified on 29 November 2026:

| Check | Result |
| --- | --- |
| Full backend Maven `verify` | **962 tests run, zero failures/errors, ten existing skips**; executable Spring Boot JAR packaged. |
| Focused spreadsheet/security checks | **81 passed**, including 1,201-row exports, multi-sheet ordering, strings/nulls, tenant/file/sheet ownership, normal bearer authorization, service-token isolation and migration reruns. |
| Full Angular suite | **381/381 passed across 56 files**, including real Home entry components, worksheet-list/specific-sheet entry, full-page/direct links, preserved parent state/scroll/focus, cancellation/races, CSV/XLS/XLSX and a 500 KB string cell. |
| Frontend production build | Passed; **458.96 kB initial / 99.30 kB estimated transfer**. Only the existing reader CSS warning remains (7.74 kB, below the unchanged 8 kB error threshold). |
| Local MySQL activation | Applied only the reviewed additive endpoint registration. Fresh read-only check confirms both private routes map to `BOOKS.VIEW`; idempotent rerun passed and counts for eleven protected tables remained unchanged. |
| Whitespace checks | Both repositories passed. |

The local catalog backup, exact applied migration and verification record are under `.local/db-backups/spreadsheet-json-20261129-125122-670/`. No service JWT configuration, user/role grants, document rows or stored spreadsheet payloads were changed. Other deployments must apply `20261129_spreadsheet_json_endpoints.sql` before using the browser JSON button.

Logs: backend `target/spreadsheet-json-full-verify.log` and `target/spreadsheet-json-focused-tests.log`; frontend `tmp/spreadsheet-json-full-tests.log` and `tmp/spreadsheet-json-production-build.log`. Angular uses HTTP/native-dialog test doubles; no live browser pixel or manual walkthrough is claimed.

Changed files for the JSON popup:

- Backend: `spreadsheet/api/SpreadsheetController.java`, `SpreadsheetReadService.java`; additive `db/manual/20261129_spreadsheet_json_endpoints.sql`; `user/AuthTestDatabase.java`; new `spreadsheet/api/SpreadsheetJsonReadTests.java` and `SpreadsheetJsonHttpTests.java`.
- Frontend: `books/components/spreadsheet-view/spreadsheet-view.component.ts`, `.html`, `.css`, `.spec.ts`; `spreadsheet-page.component.ts`; new `spreadsheet-json-entrypoints.integration.spec.ts`, `stored-json.ts`, `stored-json.spec.ts`; `books/data-access/spreadsheet-api.service.ts` and `.spec.ts`.
- Documentation: this guide. The ignored local activation helper under `target/` is an operational verification aid.

### JSON popup acceptance checks

1. On Home's CSV/XLSX tab, filter and paginate the file list. Open **View File**, select a preview sheet and row page, then click **View JSON data**. Check that JSON includes all workbook sheets and rows beyond the visible preview page. Close JSON and check the same underlying table, selection, pagination, filters and scrolling.
2. Open **View Sheet** (the worksheet-set/list entry). JSON from that list is file-scoped. Choose a sheet with **View**, open JSON again and check that only the chosen sheet appears.
3. Repeat from **Full Page** and direct `/spreadsheets/<fileId>/view?sheet=<sheetId>` links. Verify that file intent survives Full Page and a sheet link stays sheet-scoped. Test CSV, XLS and XLSX, including header-only sheets.
4. Close JSON during a slow request, reopen it, or change files/sheets. Confirm that old responses cannot reopen/overwrite it. Check loading, empty and server-error states and that repeated clicks create one in-flight request.
5. Confirm normal user authentication and `BOOKS.VIEW` are required, tenant/file/sheet mismatches are denied, and the internal service API still requires its separate service token.

The configured local MySQL migration and idempotent rerun passed. Temporary-table checks verified same-tenant name conflicts and independent cross-tenant names. Existing account/role/library fingerprints were unchanged. Private backup: `.local/db-backups/20261126_spreadsheets_7e522306/schema-catalog-before.sql`; adjacent `migration-result.log`. Log: backend `target/spreadsheet-migration.log`. No live accounts, emails or uploads were created.

- Final backend `mvn package`: **757 tests run, 748 passed, 9 skipped; zero failures/errors; executable JAR built.** Log: `target/spreadsheet-package.log`.
- Final UI full suite: **287 tests passed across 48 files** (`tmp/spreadsheet-ui-full.log`). Final viewer checks: **5 passed** (`tmp/spreadsheet-view-final.log`).
- Final UI production build: **passed** (`tmp/spreadsheet-ui-build.log`). The pre-existing reader stylesheet warning remains 7.04 kB versus the 4 kB warning budget, below the unchanged 8 kB error threshold.
- Coverage includes 0/1/499/500/501/1,200/10,001-row parsing, remainder/source positions, immutable string maps, CSV BOM/quotes/newlines/blanks, wider and duplicate headers, hidden/empty/header-only sheets, cached formulas/XLS normalization, actual JDBC batches/transactions, concurrent uniqueness, foreign-key/tenant isolation, worker/object failures and cleanup, exact originals, individual stored-sheet downloads, full 1,200-row DB JSON export, real RSA signatures, service auth without browser sessions, tab requests/colors/search/stale responses, previews and action labels.
- Browser visual verification was attempted but Windows UI automation returned `GetCursorPos failed: Access is denied (0x80070005)`. No live browser/device layout journey is claimed. Actual external identity-provider configuration is still deployment work, as described above.

Restart the backend and frontend after deployment.

## Changed files in this increment

Backend: `pom.xml`; `entity/BookUploadStatus.java`; `storage/TenantStoragePaths.java` and new `storage/DocumentFileStore.java`; `upload/controller/impl/UploadFileControllerImpl.java`; `user/service/UserDeletionService.java`; new `spreadsheet/parse/*`, `spreadsheet/persistence/SpreadsheetRepository.java`, `spreadsheet/upload/*`, `spreadsheet/api/*`, and `spreadsheet/security/*`; the two spreadsheet migrations above; corresponding parser/persistence/coordinator/API/security/storage tests plus `UploadFileControllerTests` and `AuthTestDatabase` endpoint seeding.

Frontend: new `models/document-type.config.ts`, `models/spreadsheet.models.ts`, `data-access/spreadsheet-api.service.ts`, `components/spreadsheet-table/*`, `components/spreadsheet-view/*` and tests; updated Home/search components, `book-download.service.ts`, upload-service/header supported-format labels; new Home document-type routing tests. Both READMEs link this guide. Existing PDF reader implementation and unrelated user-management changes were preserved.
