import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, DeferBlockBehavior, TestBed } from '@angular/core/testing';
import { ActivatedRoute, convertToParamMap, provideRouter, Router } from '@angular/router';
import { BehaviorSubject } from 'rxjs';
import { INITIAL_DOCUMENT_TYPE } from '../../models/document-type.config';
import { SpreadsheetDetails, SpreadsheetFile } from '../../models/spreadsheet.models';
import { HomeComponent } from '../../pages/home/home.component';
import { FileDeleteAccessService } from '../delete-upload/file-delete-access.service';
import { SpreadsheetPageComponent } from './spreadsheet-page.component';

function workbook(counts: number[], format = 'XLSX') {
  const file: SpreadsheetFile = {
    fileId: 101,
    uploadId: 7,
    fileName: format === 'CSV' ? 'Actual data.csv' : 'Actual workbook.xlsx',
    fileType: format,
    sheetCount: counts.length,
    uploadedAt: '2026-11-26T12:00:00Z',
    createdBy: 42,
    createdByName: 'Uploader',
  };
  const sheets = counts.map((count, index) => ({
    sheetId: 201 + index,
    sheetIndex: index + 1,
    sheetName: format === 'CSV' ? 'Sheet1' : `Worksheet ${index + 1}`,
    columnCount: 3,
    dataRowCount: count,
    header: { column_1: 'Name', column_2: 'Code', column_3: 'Optional' },
    uploadedAt: file.uploadedAt,
    createdBy: file.createdBy,
    rows: Array.from({ length: count }, (_, row) => ({
      rowNumber: row + 2,
      payload: {
        column_1: `Sheet ${index + 1} record ${row + 1}`,
        column_2: String(row + 1).padStart(5, '0'),
        column_3: null,
      },
    })),
  }));
  const details: SpreadsheetDetails = {
    ...file,
    sheets: sheets.map(({ rows: _rows, ...sheet }) => sheet),
  };
  return {
    file,
    details,
    sheets,
    stored: {
      fileId: file.fileId,
      fileName: file.fileName,
      sheetCount: file.sheetCount,
      uploadedAt: file.uploadedAt,
      createdBy: file.createdBy,
      sheets: sheets.map((sheet) => ({
        fileId: file.fileId,
        fileName: file.fileName,
        sheetCount: file.sheetCount,
        ...sheet,
      })),
    },
  };
}
type Dataset = ReturnType<typeof workbook>;
function preview(data: Dataset, sheet = 0, page = 0) {
  const records = data.sheets[sheet].rows.slice(page * 100, (page + 1) * 100);
  return {
    rows: records.map((record) => record.payload),
    rowNumbers: records.map((record) => record.rowNumber),
    number: page,
    size: 100,
    totalElements: data.sheets[sheet].dataRowCount,
    totalPages: Math.ceil(data.sheets[sheet].dataRowCount / 100),
  };
}
async function render(fixture: ComponentFixture<unknown>) {
  for (let tick = 0; tick < 15; ++tick) await Promise.resolve();
  fixture.detectChanges();
}
function button(host: ParentNode, text: string): HTMLButtonElement {
  const found = Array.from(host.querySelectorAll('button')).find(
    (item) => item.textContent?.trim() === text,
  );
  if (!found) throw new Error(`Missing button: ${text}`);
  return found;
}
function reader(host: HTMLElement): HTMLElement {
  const found = host.querySelector<HTMLElement>('app-spreadsheet-reader');
  if (!found) throw new Error('The full-page spreadsheet reader was not opened.');
  return found;
}
async function single(fixture: ComponentFixture<unknown>, host: HTMLElement) {
  const toggle = host.querySelector<HTMLButtonElement>('.full-page-mode')!;
  if (toggle.textContent?.trim() === 'Double Page') toggle.click();
  await render(fixture);
}
function pageNumbers(host: HTMLElement) {
  return Array.from(host.querySelectorAll('article.reader-page'), (item) =>
    item.getAttribute('data-page-number'),
  );
}
function recordCount(host: HTMLElement) {
  return host.querySelectorAll('tbody tr[data-record-row]').length;
}
function mockDialogs() {
  Object.defineProperty(HTMLDialogElement.prototype, 'showModal', {
    configurable: true,
    value() {
      this.open = true;
    },
  });
  Object.defineProperty(HTMLDialogElement.prototype, 'close', {
    configurable: true,
    value() {
      this.open = false;
      this.dispatchEvent(new Event('close'));
    },
  });
}

describe('Spreadsheet full-page reading from the library', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    mockDialogs();
    TestBed.configureTestingModule({
      imports: [HomeComponent],
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: INITIAL_DOCUMENT_TYPE, useValue: 'spreadsheet' },
        { provide: FileDeleteAccessService, useValue: { ensure: () => {}, canDelete: () => true } },
      ],
      deferBlockBehavior: DeferBlockBehavior.Playthrough,
    });
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => http.verify());

  async function open(data: Dataset, mode: 'View File' | 'View Sheet') {
    const fixture = TestBed.createComponent(HomeComponent);
    http
      .expectOne('/api/spreadsheets?page=0&size=5')
      .flush({ content: [data.file], number: 0, size: 5, totalElements: 12, totalPages: 3 });
    await render(fixture);
    button(fixture.nativeElement, mode).click();
    await render(fixture);
    http.expectOne('/api/spreadsheets/101').flush(data.details);
    await render(fixture);
    if (mode === 'View File') {
      http.expectOne('/api/spreadsheets/101/sheets/201/rows?page=0&size=100').flush(preview(data));
      await render(fixture);
    }
    return fixture;
  }

  it('opens in place and exits to the same file, selected sheet, table page, scroll and Home filter', async () => {
    const data = workbook([131, 131]);
    const fixture = await open(data, 'View File');
    const home = fixture.componentInstance;
    home.search({ query: 'Actual' });
    http
      .expectOne('/api/spreadsheets?page=0&size=5&search=Actual')
      .flush({ content: [data.file], number: 0, size: 5, totalElements: 12, totalPages: 3 });
    home.changePage(1);
    http
      .expectOne('/api/spreadsheets?page=1&size=5&search=Actual')
      .flush({ content: [data.file], number: 1, size: 5, totalElements: 12, totalPages: 3 });
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    const selector = host.querySelector<HTMLSelectElement>('#preview-sheet')!;
    selector.value = '202';
    selector.dispatchEvent(new Event('change', { bubbles: true }));
    http.expectOne('/api/spreadsheets/101/sheets/202/rows?page=0&size=100').flush(preview(data, 1));
    await render(fixture);
    button(host, 'Next rows').click();
    http
      .expectOne('/api/spreadsheets/101/sheets/202/rows?page=1&size=100')
      .flush(preview(data, 1, 1));
    await render(fixture);
    const viewer = host.querySelector('app-spreadsheet-view');
    const table = host.querySelector<HTMLElement>('.sheet-table')!;
    const content = host.querySelector<HTMLElement>('.sheet-content')!;
    table.scrollTop = 173;
    table.scrollLeft = 81;
    content.scrollTop = 35;
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigate');
    const navigateUrl = vi.spyOn(TestBed.inject(Router), 'navigateByUrl');
    button(host, 'Full Page').click();
    await render(fixture);
    http.expectOne('/api/spreadsheets/101/data').flush(JSON.stringify(data.stored));
    await render(fixture);
    const reading = reader(host);
    expect(reading.querySelector('.book-cover')!.textContent).toContain('Worksheet 1');
    expect(reading.querySelector('.book-cover')!.textContent).toContain('Worksheet 2');
    expect(recordCount(reading)).toBe(0);
    button(reading, 'Next').click();
    await render(fixture);
    expect(reading.textContent).toContain('Sheet 1 record 1');
    button(reading, 'Exit').click();
    await render(fixture);
    expect(host.querySelector('app-spreadsheet-reader')).toBeNull();
    expect(host.querySelector('app-spreadsheet-view')).toBe(viewer);
    expect(host.querySelector('.sheet-table')).toBe(table);
    expect([table.scrollTop, table.scrollLeft, content.scrollTop]).toEqual([173, 81, 35]);
    expect(selector.value).toBe('202');
    expect(content.textContent).toContain('Page 2 / 2');
    expect(home.resultPage()).toBe(1);
    expect(home.activeFilterCount()).toBe(1);
    expect(home.selectedSpreadsheet()?.file.fileId).toBe(101);
    expect(navigate).not.toHaveBeenCalled();
    expect(navigateUrl).not.toHaveBeenCalled();
    http.expectNone((request) => request.method === 'GET');
    button(host, 'View JSON data').click();
    http.expectOne('/api/spreadsheets/101/data').flush(JSON.stringify(data.stored));
    await render(fixture);
    expect(host.querySelector<HTMLDialogElement>('.json-dialog')!.open).toBe(true);
    button(host.querySelector('.json-dialog')!, 'Close').click();
    await render(fixture);
    expect(host.querySelector('.sheet-table')).toBe(table);
    fixture.destroy();
  });

  it('reads a CSV with 31 actual records as 15, 15 and 1, with a cover in both modes', async () => {
    const data = workbook([31], 'CSV');
    const fixture = await open(data, 'View File');
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'Full Page').click();
    await render(fixture);
    http.expectOne('/api/spreadsheets/101/data').flush(JSON.stringify(data.stored));
    await render(fixture);
    const reading = reader(host);
    const cover = reading.querySelector('.book-cover')!.textContent!;
    expect(cover.indexOf(data.file.fileName)).toBeLessThan(cover.indexOf('Sheet1'));
    expect(button(reading, 'Previous').disabled).toBe(true);
    await single(fixture, reading);
    button(reading, 'Next').click();
    await render(fixture);
    expect(pageNumbers(reading)).toEqual(['1']);
    expect(recordCount(reading)).toBe(15);
    expect(reading.textContent).toContain('Sheet 1 record 1');
    button(reading, 'Next').click();
    await render(fixture);
    expect(pageNumbers(reading)).toEqual(['2']);
    expect(recordCount(reading)).toBe(15);
    expect(reading.textContent).toContain('Sheet 1 record 16');
    button(reading, 'Next').click();
    await render(fixture);
    expect(pageNumbers(reading)).toEqual(['3']);
    expect(recordCount(reading)).toBe(1);
    expect(reading.textContent).toContain('00031');
    expect(button(reading, 'Next').disabled).toBe(true);
    button(reading, 'Single Page').click();
    await render(fixture);
    expect(pageNumbers(reading)).toContain('3');
    expect(recordCount(reading)).toBe(1);
    button(reading, 'Double Page').click();
    await render(fixture);
    expect(pageNumbers(reading)).toEqual(['3']);
    button(reading, 'Previous').click();
    await render(fixture);
    button(reading, 'Previous').click();
    await render(fixture);
    button(reading, 'Previous').click();
    await render(fixture);
    expect(reading.querySelector('.book-cover')).not.toBeNull();
    expect(recordCount(reading)).toBe(0);
    button(reading, 'Single Page').click();
    await render(fixture);
    expect(reading.querySelector('.book-cover')).not.toBeNull();
    button(reading, 'Next').click();
    await render(fixture);
    expect(pageNumbers(reading)).toEqual(['1', '2']);
    expect(recordCount(reading)).toBe(30);
    button(reading, 'Next').click();
    await render(fixture);
    expect(pageNumbers(reading)).toEqual(['3']);
    expect(recordCount(reading)).toBe(1);
    fixture.destroy();
  });

  it('reads only the explicitly selected sheet from the worksheet set', async () => {
    const data = workbook([17, 31]);
    const fixture = await open(data, 'View Sheet');
    const host: HTMLElement = fixture.nativeElement;
    host.querySelector<HTMLButtonElement>('[aria-label="View sheet: Worksheet 2"]')!.click();
    http.expectOne('/api/spreadsheets/101/sheets/202/rows?page=0&size=100').flush(preview(data, 1));
    await render(fixture);
    button(host, 'Full Page').click();
    await render(fixture);
    http
      .expectOne('/api/spreadsheets/101/sheets/202/data')
      .flush(JSON.stringify({ ...data.file, ...data.sheets[1] }));
    await render(fixture);
    const reading = reader(host);
    expect(reading.querySelector('.book-cover')!.textContent).toContain('Worksheet 2');
    expect(reading.querySelector('.book-cover')!.textContent).not.toContain('Worksheet 1');
    await single(fixture, reading);
    button(reading, 'Next').click();
    await render(fixture);
    expect(recordCount(reading)).toBe(15);
    expect(reading.textContent).toContain('Sheet 2 record 1');
    expect(reading.textContent).not.toContain('Sheet 1 record');
    button(reading, 'Exit').click();
    await render(fixture);
    expect(host.querySelector('.sheet-selection')!.textContent).toContain('Worksheet 2');
    expect(fixture.componentInstance.selectedSpreadsheet()?.mode).toBe('sheets');
    fixture.destroy();
  });
});

describe('Routed workbook full-page reading', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    mockDialogs();
    const params = new BehaviorSubject(convertToParamMap({ fileId: '101' }));
    const query = new BehaviorSubject(
      convertToParamMap({ sheet: '202', row: '1', jsonScope: 'file' }),
    );
    TestBed.configureTestingModule({
      imports: [SpreadsheetPageComponent],
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        {
          provide: ActivatedRoute,
          useValue: {
            paramMap: params,
            queryParamMap: query,
            snapshot: { paramMap: params.value, queryParamMap: query.value, data: {} },
          },
        },
      ],
    });
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => http.verify());

  it('starts on a cover, keeps workbook sheets separate and ordered, and exits to the restored table page', async () => {
    const data = workbook([31, 131, 0]);
    const fixture = TestBed.createComponent(SpreadsheetPageComponent);
    fixture.detectChanges();
    http.expectOne('/api/spreadsheets/101').flush(data.details);
    await render(fixture);
    http
      .expectOne('/api/spreadsheets/101/sheets/202/rows?page=1&size=100')
      .flush(preview(data, 1, 1));
    await render(fixture);
    http.expectOne('/api/spreadsheets/101/data').flush(JSON.stringify(data.stored));
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    const reading = reader(host);
    const cover = reading.querySelector('.book-cover')!.textContent!;
    expect(cover.indexOf('Worksheet 1')).toBeLessThan(cover.indexOf('Worksheet 2'));
    expect(cover.indexOf('Worksheet 2')).toBeLessThan(cover.indexOf('Worksheet 3'));
    await single(fixture, reading);
    const names: string[] = [];
    for (let page = 1; page <= 4; ++page) {
      button(reading, 'Next').click();
      await render(fixture);
      const paper = reading.querySelector<HTMLElement>('article.reader-page')!;
      names.push(paper.textContent!);
      expect(paper.querySelectorAll('thead th').length).toBeGreaterThanOrEqual(3);
      expect(recordCount(reading)).toBe(page === 3 ? 1 : 15);
    }
    expect(names[0]).toContain('Worksheet 1');
    expect(names[0]).toContain('Sheet 1 record 1');
    expect(names[1]).toContain('Worksheet 1');
    expect(names[1]).toContain('Sheet 1 record 16');
    expect(names[2]).toContain('Worksheet 1');
    expect(names[2]).toContain('Sheet 1 record 31');
    expect(names[3]).toContain('Worksheet 2');
    expect(names[3]).toContain('Sheet 2 record 1');
    expect(names[3]).not.toContain('Sheet 1 record');
    button(reading, 'Exit').click();
    await render(fixture);
    expect(host.querySelector('app-spreadsheet-reader')).toBeNull();
    expect(host.querySelector<HTMLSelectElement>('#preview-sheet')!.value).toBe('202');
    expect(host.querySelector('.sheet-content')!.textContent).toContain('Page 2 / 2');
    http.expectNone((request) => request.method === 'GET');
    fixture.destroy();
  });
});
