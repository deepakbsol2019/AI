import {
  buildSpreadsheetReader,
  nextSpreadsheetPosition,
  previousSpreadsheetPosition,
  spreadsheetVisiblePages,
} from './spreadsheet-reader';
import type { ReaderPageMode } from './reader-spreads';

function storedSheet(sheetId = 11, count = 31, sheetIndex = 1, sheetName = 'January') {
  return {
    fileId: 7,
    fileName: 'Actual workbook.xlsx',
    sheetCount: 2,
    sheetId,
    sheetIndex,
    sheetName,
    columnCount: 2,
    dataRowCount: count,
    header: { column_1: 'Code', column_2: 'Value' },
    rows: Array.from({ length: count }, (_, index) => ({
      rowNumber: index + 2,
      payload: { column_1: `00${index + 1}`, column_2: index % 2 ? null : '12.00' },
    })),
  };
}
function workbook(sheets: unknown[] = [storedSheet()]) {
  return { fileId: 7, fileName: 'Actual workbook.xlsx', sheetCount: sheets.length, sheets };
}

describe('Spreadsheet logical reading pages', () => {
  it('makes exactly 15, 15 and 1 records from 31, excluding repeated column headers', () => {
    const source = storedSheet();
    const result = buildSpreadsheetReader(workbook([source]), 7);
    expect(result.pages.map((page) => page.records.length)).toEqual([15, 15, 1]);
    expect(result.pages.map((page) => [page.firstRecord, page.lastRecord])).toEqual([
      [1, 15],
      [16, 30],
      [31, 31],
    ]);
    expect(result.pages.map((page) => page.sheetPageNumber)).toEqual([1, 2, 3]);
    expect(result.pages.every((page) => page.sheetPageCount === 3)).toBe(true);
    expect(result.pages.flatMap((page) => page.records)).toEqual(source.rows);
    expect(
      result.pages.every(
        (page) => page.sheetName === 'January' && page.header['column_1'] === 'Code',
      ),
    ).toBe(true);
  });

  it('finishes sheets in original order and never mixes their rows on a logical page', () => {
    const first = storedSheet(11, 16, 1, 'First');
    const third = storedSheet(13, 1, 3, 'Third');
    const empty = storedSheet(12, 0, 2, 'Empty middle sheet');
    const result = buildSpreadsheetReader(workbook([third, empty, first]), 7);
    expect(result.sheets.map((sheet) => sheet.sheetName)).toEqual([
      'First',
      'Empty middle sheet',
      'Third',
    ]);
    expect(result.pages.map((page) => [page.sheetId, page.records.length])).toEqual([
      [11, 15],
      [11, 1],
      [13, 1],
    ]);
    expect(result.pages.map((page) => page.pageNumber)).toEqual([1, 2, 3]);
  });

  it('uses only the actual chosen sheet and retains its original index and name', () => {
    const source = storedSheet(22, 31, 4, 'Chosen sheet');
    const result = buildSpreadsheetReader(source, 7, 22);
    expect(result.sheets).toHaveLength(1);
    expect(result.sheets[0].sheetIndex).toBe(4);
    expect(result.sheets[0].sheetName).toBe('Chosen sheet');
    expect(result.pages.every((page) => page.sheetId === 22)).toBe(true);
  });

  it('preserves actual CSV metadata without creating extra sheets or changing cell values', () => {
    const source = storedSheet(11, 2, 1, 'Sheet1');
    source.fileName = 'Actual.csv';
    const result = buildSpreadsheetReader(
      { fileId: 7, fileName: 'Actual.csv', sheetCount: 1, sheets: [source] },
      7,
    );
    expect(result.fileName).toBe('Actual.csv');
    expect(result.sheets.map((sheet) => sheet.sheetName)).toEqual(['Sheet1']);
    expect(result.pages[0].records[0].payload).toEqual({ column_1: '001', column_2: '12.00' });
    expect(result.pages[0].records[1].payload['column_2']).toBeNull();
  });

  it('uses the complete API dataset rather than stopping at a 100-row preview boundary', () => {
    const result = buildSpreadsheetReader(workbook([storedSheet(11, 121)]), 7);
    expect(result.pages).toHaveLength(9);
    expect(result.pages.at(-1)?.records[0].rowNumber).toBe(122);
    expect(result.pages.flatMap((page) => page.records)).toHaveLength(121);
  });

  it('retains every wide-table column in numeric positional order', () => {
    const source = storedSheet(11, 1);
    const header = Object.fromEntries(
      Array.from({ length: 12 }, (_, index) => [
        `column_${index + 1}`,
        `Heading ${index + 1}`,
      ]).reverse(),
    );
    const payload = Object.fromEntries(Object.keys(header).map((column) => [column, column]));
    const result = buildSpreadsheetReader(
      workbook([{ ...source, columnCount: 12, header, rows: [{ rowNumber: 2, payload }] }]),
      7,
    );
    expect(result.pages[0].columns).toEqual(
      Array.from({ length: 12 }, (_, index) => `column_${index + 1}`),
    );
    expect(result.pages[0].records[0].payload['column_12']).toBe('column_12');
  });

  it('retains empty sheet metadata for the cover without creating fake record pages', () => {
    const empty = buildSpreadsheetReader(workbook([storedSheet(11, 0)]), 7);
    expect(empty.sheets[0].sheetName).toBe('January');
    expect(empty.sheets[0].records).toEqual([]);
    expect(empty.pages).toEqual([]);
    expect(buildSpreadsheetReader(workbook([]), 7).sheets).toEqual([]);
    expect(nextSpreadsheetPosition(0, empty.pages.length, 'double')).toBeNull();
  });

  it.each([
    { source: workbook(), file: 8, sheet: undefined },
    { source: storedSheet(), file: 7, sheet: 12 },
    { source: workbook(), file: 7, sheet: 11 },
    { source: storedSheet(), file: 7, sheet: undefined },
    { source: { ...workbook(), sheetCount: 3 }, file: 7, sheet: undefined },
    { source: workbook([{ ...storedSheet(), dataRowCount: 1000 }]), file: 7, sheet: undefined },
    { source: workbook([storedSheet(), storedSheet()]), file: 7, sheet: undefined },
    { source: workbook([{ ...storedSheet(), fileId: 9 }]), file: 7, sheet: undefined },
  ])('rejects wrong scope or incomplete stored records: %#', ({ source, file, sheet }) => {
    expect(() => buildSpreadsheetReader(source, file, sheet)).toThrow('stored spreadsheet data');
  });

  it('rejects preview-shaped responses and unordered/duplicate source rows instead of inventing values', () => {
    expect(() => buildSpreadsheetReader({ rows: [], totalElements: 31 }, 7)).toThrow();
    const source = storedSheet(11, 2);
    source.rows[1].rowNumber = 2;
    expect(() => buildSpreadsheetReader(workbook([source]), 7)).toThrow();
  });
});

describe('Spreadsheet cover and spread navigation', () => {
  it.each<ReaderPageMode>(['single', 'double'])(
    'starts on a standalone cover in %s mode',
    (mode) => {
      expect(spreadsheetVisiblePages(0, 3, mode)).toEqual([]);
      expect(previousSpreadsheetPosition(0, 3, mode)).toBeNull();
      expect(nextSpreadsheetPosition(0, 3, mode)).toBe(1);
      expect(previousSpreadsheetPosition(1, 3, mode)).toBe(0);
    },
  );

  it('advances single pages and returns from the first data page to the cover', () => {
    expect(spreadsheetVisiblePages(1, 3, 'single')).toEqual([1]);
    expect(nextSpreadsheetPosition(1, 3, 'single')).toBe(2);
    expect(nextSpreadsheetPosition(2, 3, 'single')).toBe(3);
    expect(nextSpreadsheetPosition(3, 3, 'single')).toBeNull();
    expect(previousSpreadsheetPosition(3, 3, 'single')).toBe(2);
    expect(previousSpreadsheetPosition(1, 3, 'single')).toBe(0);
  });

  it('moves full double spreads without skipping/duplicating an odd final page', () => {
    const seen: number[] = [];
    let position: number | null = 0;
    while (position !== null) {
      seen.push(...spreadsheetVisiblePages(position, 5, 'double'));
      position = nextSpreadsheetPosition(position, 5, 'double');
    }
    expect(seen).toEqual([1, 2, 3, 4, 5]);
    expect(spreadsheetVisiblePages(5, 5, 'double')).toEqual([5]);
    expect(previousSpreadsheetPosition(5, 5, 'double')).toBe(3);
    expect(previousSpreadsheetPosition(3, 5, 'double')).toBe(1);
  });

  it('keeps page 2 as the left page on switching modes, with inverse non-overlapping spreads', () => {
    const position = 2;
    const anchor = position;
    expect(spreadsheetVisiblePages(position, 5, 'double', anchor)).toEqual([2, 3]);
    expect(nextSpreadsheetPosition(position, 5, 'double', anchor)).toBe(4);
    expect(previousSpreadsheetPosition(4, 5, 'double', anchor)).toBe(2);
    expect(previousSpreadsheetPosition(position, 5, 'double', anchor)).toBe(1);
    expect(spreadsheetVisiblePages(1, 5, 'double', anchor)).toEqual([1]);
    expect(nextSpreadsheetPosition(1, 5, 'double', anchor)).toBe(2);
    expect(spreadsheetVisiblePages(position, 5, 'single', anchor)).toEqual([2]);
  });

  it.each([0, 1, 2, 3, 4, 5, 31])(
    'covers every logical page once in both double alignments for count %i',
    (count) => {
      for (const anchor of [1, 2]) {
        const seen: number[] = [];
        let position: number | null = 0;
        while (position !== null) {
          seen.push(...spreadsheetVisiblePages(position, count, 'double', anchor));
          const next: number | null = nextSpreadsheetPosition(position, count, 'double', anchor);
          if (next !== null)
            expect(previousSpreadsheetPosition(next, count, 'double', anchor)).toBe(position);
          position = next;
        }
        expect(seen).toEqual(Array.from({ length: count }, (_, index) => index + 1));
      }
    },
  );
});
