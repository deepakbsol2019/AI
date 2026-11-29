import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, DeferBlockBehavior, TestBed } from '@angular/core/testing';
import { ActivatedRoute, convertToParamMap, provideRouter, Router } from '@angular/router';
import { BehaviorSubject } from 'rxjs';
import { INITIAL_DOCUMENT_TYPE } from '../../models/document-type.config';
import { FileDeleteAccessService } from '../delete-upload/file-delete-access.service';
import { HomeComponent } from '../../pages/home/home.component';
import { SpreadsheetPageComponent } from './spreadsheet-page.component';

const file = {
  fileId: 101,
  uploadId: 7,
  fileName: 'Payroll.xlsx',
  fileType: 'XLSX',
  sheetCount: 2,
  uploadedAt: '2026-11-26T12:00:00Z',
  createdBy: 42,
  createdByName: 'Uploader',
};
const first = {
  sheetId: 201,
  sheetIndex: 1,
  sheetName: 'Employees',
  columnCount: 1,
  dataRowCount: 1200,
  header: { column_1: 'Code' },
  uploadedAt: file.uploadedAt,
  createdBy: 42,
};
const second = { ...first, sheetId: 202, sheetIndex: 2, sheetName: 'Departments' };
const details = { ...file, sheets: [first, second] };
const page = { content: [file], number: 0, size: 5, totalElements: 12, totalPages: 3 };
const rows = {
  rows: [{ column_1: 'preview only' }],
  rowNumbers: [2],
  number: 0,
  size: 100,
  totalElements: 1200,
  totalPages: 12,
};
const storedSheet = (sheet = first) => ({
  fileId: file.fileId,
  fileName: file.fileName,
  sheetCount: 2,
  ...sheet,
  rows: [{ rowNumber: 1201, payload: { column_1: '0012', column_2: null } }],
});
const storedFile = { ...file, sheets: [storedSheet(first), storedSheet(second)] };

async function render(fixture: ComponentFixture<unknown>) {
  for (let tick = 0; tick < 12; tick++) await Promise.resolve();
  fixture.detectChanges();
}
function button(host: HTMLElement, label: string): HTMLButtonElement {
  const found = Array.from(host.querySelectorAll('button')).find(
    (item) => item.textContent?.trim() === label,
  );
  if (!found) throw new Error(`Missing button: ${label}`);
  return found;
}
function closeJson(host: HTMLElement) {
  button(host.querySelector<HTMLElement>('.json-dialog')!, 'Close').click();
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

describe('Stored JSON from Home spreadsheet entry points', () => {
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

  it('keeps Home search, file, preview pagination and scrolling when whole-file JSON closes', async () => {
    const fixture = TestBed.createComponent(HomeComponent);
    http.expectOne('/api/spreadsheets?page=0&size=5').flush(page);
    fixture.componentInstance.search({ query: 'Payroll' });
    http.expectOne('/api/spreadsheets?page=0&size=5&search=Payroll').flush(page);
    fixture.componentInstance.changePage(1);
    http.expectOne('/api/spreadsheets?page=1&size=5&search=Payroll').flush({ ...page, number: 1 });
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'View File').click();
    await render(fixture);
    http.expectOne('/api/spreadsheets/101').flush(details);
    await render(fixture);
    http.expectOne('/api/spreadsheets/101/sheets/201/rows?page=0&size=100').flush(rows);
    await render(fixture);
    button(host, 'Next rows').click();
    http
      .expectOne('/api/spreadsheets/101/sheets/201/rows?page=1&size=100')
      .flush({ ...rows, number: 1, rowNumbers: [102] });
    await render(fixture);
    const viewer = host.querySelector('app-spreadsheet-view');
    const table = host.querySelector<HTMLElement>('.sheet-table')!;
    const content = host.querySelector<HTMLElement>('.sheet-content')!;
    table.scrollTop = 171;
    table.scrollLeft = 63;
    content.scrollTop = 29;
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigateByUrl');
    button(host, 'View JSON data').click();
    const jsonRequest = http.expectOne('/api/spreadsheets/101/data');
    expect(jsonRequest.request.responseType).toBe('text');
    jsonRequest.flush(JSON.stringify(storedFile));
    await render(fixture);
    expect(JSON.parse(host.querySelector('.json-dialog pre')!.textContent!)).toEqual(storedFile);
    expect(host.querySelector('.json-dialog pre')!.textContent).not.toContain('preview only');
    closeJson(host);
    await render(fixture);
    expect(host.querySelector('app-spreadsheet-view')).toBe(viewer);
    expect(host.querySelector('.sheet-table')).toBe(table);
    expect([table.scrollTop, table.scrollLeft, content.scrollTop]).toEqual([171, 63, 29]);
    expect(host.querySelector<HTMLDialogElement>('.spreadsheet-dialog')!.open).toBe(true);
    expect(host.querySelector('.sheet-content')!.textContent).toContain('Page 2 / 12');
    expect(fixture.componentInstance.resultPage()).toBe(1);
    expect(fixture.componentInstance.activeFilterCount()).toBe(1);
    expect(fixture.componentInstance.selectedSpreadsheet()?.file.fileId).toBe(101);
    expect(navigate).not.toHaveBeenCalled();
    http.expectNone((request) => request.method === 'GET');
    fixture.destroy();
  });

  it('uses all-file JSON for the sheet set, then only the chosen sheet after View', async () => {
    const fixture = TestBed.createComponent(HomeComponent);
    http.expectOne('/api/spreadsheets?page=0&size=5').flush(page);
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'View Sheet').click();
    await render(fixture);
    http.expectOne('/api/spreadsheets/101').flush(details);
    await render(fixture);
    button(host, 'View JSON data').click();
    http.expectOne('/api/spreadsheets/101/data').flush(JSON.stringify(storedFile));
    await render(fixture);
    closeJson(host);
    await render(fixture);
    expect(host.querySelectorAll('[aria-label^="View sheet:"]')).toHaveLength(2);
    host.querySelector<HTMLButtonElement>('[aria-label="View sheet: Departments"]')!.click();
    http.expectOne('/api/spreadsheets/101/sheets/202/rows?page=0&size=100').flush(rows);
    await render(fixture);
    button(host, 'View JSON data').click();
    http
      .expectOne('/api/spreadsheets/101/sheets/202/data')
      .flush(JSON.stringify(storedSheet(second)));
    await render(fixture);
    expect(host.querySelector('.json-dialog')!.textContent).toContain('Departments');
    expect(JSON.parse(host.querySelector('.json-dialog pre')!.textContent!)).toEqual(
      storedSheet(second),
    );
    closeJson(host);
    await render(fixture);
    expect(host.querySelector('.sheet-selection')!.textContent).toContain('Departments');
    expect(fixture.componentInstance.selectedSpreadsheet()?.mode).toBe('sheets');
    fixture.destroy();
  });
});

describe('Stored JSON from routed spreadsheet file and sheet links', () => {
  let http: HttpTestingController;
  let query: BehaviorSubject<ReturnType<typeof convertToParamMap>>;
  beforeEach(() => {
    mockDialogs();
    query = new BehaviorSubject(convertToParamMap({}));
    const params = new BehaviorSubject(convertToParamMap({ fileId: '101' }));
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

  it.each([
    { parameters: {}, sheet: 201, endpoint: '/api/spreadsheets/101/data' },
    {
      parameters: { sheet: '202', row: '2' },
      sheet: 202,
      endpoint: '/api/spreadsheets/101/sheets/202/data',
    },
    {
      parameters: { sheet: '202', row: '2', jsonScope: 'file' },
      sheet: 202,
      endpoint: '/api/spreadsheets/101/data',
    },
  ])(
    'honors direct/full-page entry $endpoint with $parameters',
    async ({ parameters, sheet, endpoint }) => {
      query.next(convertToParamMap(parameters));
      const fixture = TestBed.createComponent(SpreadsheetPageComponent);
      fixture.detectChanges();
      http.expectOne('/api/spreadsheets/101').flush(details);
      await render(fixture);
      const previewPage = parameters.row ? 2 : 0;
      http
        .expectOne(`/api/spreadsheets/101/sheets/${sheet}/rows?page=${previewPage}&size=100`)
        .flush({ ...rows, number: previewPage });
      await render(fixture);
      const host: HTMLElement = fixture.nativeElement;
      const navigate = vi.spyOn(TestBed.inject(Router), 'navigateByUrl');
      // Routed reading is separate: Exit its pending request before opening JSON.
      const readingRequest = http.expectOne(endpoint);
      button(host.querySelector<HTMLElement>('app-spreadsheet-reader')!, 'Exit').click();
      await render(fixture);
      expect(readingRequest.cancelled).toBe(true);
      button(host, 'View JSON data').click();
      http
        .expectOne(endpoint)
        .flush(JSON.stringify(endpoint.endsWith('/202/data') ? storedSheet(second) : storedFile));
      await render(fixture);
      closeJson(host);
      await render(fixture);
      expect(host.querySelector<HTMLDialogElement>('.spreadsheet-dialog')!.open).toBe(true);
      expect(host.querySelector('.sheet-content')!.textContent).toContain(
        `Page ${previewPage + 1} / 12`,
      );
      expect(navigate).not.toHaveBeenCalled();
      http.expectNone((request) => request.method === 'GET');
      fixture.destroy();
    },
  );

  it('rejects an invalid sheet link instead of silently fetching whole-file JSON', () => {
    query.next(convertToParamMap({ sheet: 'invalid' }));
    const fixture = TestBed.createComponent(SpreadsheetPageComponent);
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('app-spreadsheet-view')).toBeNull();
    http.expectNone((request) => request.url.startsWith('/api/spreadsheets'));
    fixture.destroy();
  });
});
