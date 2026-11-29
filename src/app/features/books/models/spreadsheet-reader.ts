import type { ReaderPageMode } from './reader-spreads';

export const SPREADSHEET_RECORDS_PER_PAGE = 15;

export interface SpreadsheetReadingRecord {
  readonly rowNumber: number;
  readonly payload: Readonly<Record<string, string | null>>;
}

export interface SpreadsheetReadingSheet {
  readonly sheetId: number;
  readonly sheetIndex: number;
  readonly sheetName: string;
  readonly header: Readonly<Record<string, string>>;
  readonly columns: readonly string[];
  readonly records: readonly SpreadsheetReadingRecord[];
  readonly dataRowCount: number;
}

export interface SpreadsheetReadingPage {
  readonly pageNumber: number;
  readonly sheetId: number;
  readonly sheetName: string;
  readonly header: Readonly<Record<string, string>>;
  readonly columns: readonly string[];
  readonly records: readonly SpreadsheetReadingRecord[];
  readonly sheetPageNumber: number;
  readonly sheetPageCount: number;
  readonly firstRecord: number;
  readonly lastRecord: number;
}

export interface SpreadsheetReadingDocument {
  readonly fileId: number;
  readonly fileName: string;
  readonly sheets: readonly SpreadsheetReadingSheet[];
  readonly pages: readonly SpreadsheetReadingPage[];
}

const INVALID_DATA =
  'The stored spreadsheet data is incomplete or does not match the selected file or sheet. Please try again.';

function requireData(condition: unknown): asserts condition {
  if (!condition) throw new Error(INVALID_DATA);
}

function object(value: unknown): Record<string, unknown> {
  requireData(value !== null && typeof value === 'object' && !Array.isArray(value));
  return value as Record<string, unknown>;
}

function positiveInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0;
}

function nonnegativeInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}

function name(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

function sheetFromStoredData(
  value: unknown,
  fileId: number,
  fileName: string,
): SpreadsheetReadingSheet {
  const sheet = object(value);
  requireData(sheet['fileId'] === fileId && sheet['fileName'] === fileName);
  requireData(positiveInteger(sheet['sheetId']) && positiveInteger(sheet['sheetIndex']));
  requireData(name(sheet['sheetName']));
  requireData(
    nonnegativeInteger(sheet['columnCount']) && nonnegativeInteger(sheet['dataRowCount']),
  );
  requireData(Array.isArray(sheet['rows']) && sheet['rows'].length === sheet['dataRowCount']);
  const storedHeader = object(sheet['header']);
  // Positional column keys preserve duplicate labels, blank cells and every wide-table column.
  const columns = Array.from({ length: sheet['columnCount'] }, (_, index) => `column_${index + 1}`);
  requireData(Object.keys(storedHeader).length === columns.length);
  const header: Record<string, string> = {};
  for (const column of columns) {
    requireData(Object.hasOwn(storedHeader, column) && typeof storedHeader[column] === 'string');
    header[column] = storedHeader[column];
  }
  requireData(columns.length > 0 || sheet['rows'].length === 0);
  let previousRow = 1;
  const records = sheet['rows'].map((value): SpreadsheetReadingRecord => {
    const row = object(value);
    requireData(positiveInteger(row['rowNumber']) && row['rowNumber'] > previousRow);
    previousRow = row['rowNumber'];
    const payload = object(row['payload']);
    requireData(Object.keys(payload).length === columns.length);
    for (const column of columns)
      requireData(
        Object.hasOwn(payload, column) &&
          (payload[column] === null || typeof payload[column] === 'string'),
      );
    // Retain the API values rather than coercing numeric-looking strings or replacing nulls.
    return { rowNumber: row['rowNumber'], payload: payload as Record<string, string | null> };
  });
  return {
    sheetId: sheet['sheetId'],
    sheetIndex: sheet['sheetIndex'],
    sheetName: sheet['sheetName'],
    header,
    columns,
    records,
    dataRowCount: sheet['dataRowCount'],
  };
}

/** Build logical reading pages from the complete stored-data API, never a preview RowsPage. */
export function buildSpreadsheetReader(
  raw: unknown,
  fileId: number,
  sheetId?: number | null,
): SpreadsheetReadingDocument {
  requireData(positiveInteger(fileId) && (sheetId == null || positiveInteger(sheetId)));
  const data = object(raw);
  const fileName = data['fileName'];
  requireData(data['fileId'] === fileId && name(fileName));
  requireData(nonnegativeInteger(data['sheetCount']));
  let sheets: SpreadsheetReadingSheet[];
  if (sheetId != null) {
    requireData(
      data['sheetId'] === sheetId && !Object.hasOwn(data, 'sheets') && data['sheetCount'] > 0,
    );
    sheets = [sheetFromStoredData(data, fileId, fileName)];
  } else {
    requireData(Array.isArray(data['sheets']) && data['sheets'].length === data['sheetCount']);
    sheets = data['sheets'].map((sheet) => sheetFromStoredData(sheet, fileId, fileName));
    requireData(new Set(sheets.map((sheet) => sheet.sheetId)).size === sheets.length);
    requireData(new Set(sheets.map((sheet) => sheet.sheetIndex)).size === sheets.length);
    sheets.sort((left, right) => left.sheetIndex - right.sheetIndex);
  }
  const pages: SpreadsheetReadingPage[] = [];
  for (const sheet of sheets) {
    const sheetPageCount = Math.ceil(sheet.records.length / SPREADSHEET_RECORDS_PER_PAGE);
    for (let offset = 0; offset < sheet.records.length; offset += SPREADSHEET_RECORDS_PER_PAGE) {
      const records = sheet.records.slice(offset, offset + SPREADSHEET_RECORDS_PER_PAGE);
      pages.push({
        pageNumber: pages.length + 1,
        sheetId: sheet.sheetId,
        sheetName: sheet.sheetName,
        header: sheet.header,
        columns: sheet.columns,
        records,
        sheetPageNumber: offset / SPREADSHEET_RECORDS_PER_PAGE + 1,
        sheetPageCount,
        firstRecord: offset + 1,
        lastRecord: offset + records.length,
      });
    }
  }
  return { fileId, fileName, sheets, pages };
}

function pageStart(position: number, count: number, mode: ReaderPageMode, anchor: number): number {
  const current = Math.min(count, Math.max(0, Math.floor(position)));
  if (current === 0 || mode === 'single') return current;
  // A switch at an even page makes page 1 a leading singleton. The rest still form
  // disjoint spreads, so Previous/Next are inverse without moving the current left page.
  const firstPair = anchor % 2 === 0 ? 2 : 1;
  return current < firstPair ? current : firstPair + Math.floor((current - firstPair) / 2) * 2;
}

/** Position zero is the cover, which never shares a spread with data records. */
export function spreadsheetVisiblePages(
  position: number,
  count: number,
  mode: ReaderPageMode,
  spreadAnchor = 1,
): number[] {
  if (count < 1 || position <= 0) return [];
  const start = pageStart(position, count, mode, spreadAnchor);
  if (mode === 'single' || (start === 1 && spreadAnchor % 2 === 0) || start === count)
    return [start];
  return [start, start + 1];
}

export function nextSpreadsheetPosition(
  position: number,
  count: number,
  mode: ReaderPageMode,
  spreadAnchor = 1,
): number | null {
  if (count < 1) return null;
  if (position <= 0) return 1;
  const pages = spreadsheetVisiblePages(position, count, mode, spreadAnchor);
  const next = pages[pages.length - 1] + 1;
  return next <= count ? next : null;
}

export function previousSpreadsheetPosition(
  position: number,
  count: number,
  mode: ReaderPageMode,
  spreadAnchor = 1,
): number | null {
  if (count < 1 || position <= 0) return null;
  const start = pageStart(position, count, mode, spreadAnchor);
  if (start === 1) return 0;
  if (mode === 'single' || (start === 2 && spreadAnchor % 2 === 0)) return start - 1;
  return start - 2;
}
