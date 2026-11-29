import { TestBed } from '@angular/core/testing';
import { HttpErrorResponse } from '@angular/common/http';
import { provideRouter, Router } from '@angular/router';
import { of, Subject } from 'rxjs';
import { AuthBoundaryService } from '../../../user/services/auth-boundary.service';
import { BookDownloadService } from '../../data-access/book-download.service';
import { SpreadsheetApiService } from '../../data-access/spreadsheet-api.service';
import { SpreadsheetDetails, SpreadsheetRowsPage } from '../../models/spreadsheet.models';
import { SpreadsheetViewComponent } from './spreadsheet-view.component';

const file = {
  fileId: 101,
  uploadId: 7,
  fileName: 'Payroll_November.xlsx',
  fileType: 'XLSX',
  sheetCount: 2,
  uploadedAt: '2026-11-26T12:00:00Z',
  createdBy: 42,
  createdByName: 'Deepak Kumar',
};
const first = {
  sheetId: 201,
  sheetIndex: 1,
  sheetName: 'Employees',
  columnCount: 3,
  dataRowCount: 1200,
  header: { column_1: 'Employee ID', column_2: 'Name', column_3: '' },
  uploadedAt: file.uploadedAt,
  createdBy: 42,
};
const second = { ...first, sheetId: 202, sheetIndex: 2, sheetName: 'Departments', dataRowCount: 1 };
const detail: SpreadsheetDetails = { ...file, sheets: [second, first] };
const rowPage: SpreadsheetRowsPage = {
  rows: [{ column_1: '0012', column_2: 'Deepak', column_3: '' }],
  rowNumbers: [2],
  number: 0,
  size: 100,
  totalElements: 1200,
  totalPages: 12,
};

describe('Spreadsheet file and sheet views', () => {
  let metadata: Subject<SpreadsheetDetails>;
  let rows: Subject<SpreadsheetRowsPage>;
  let json: Subject<string>;
  const api = {
    details: vi.fn(),
    rows: vi.fn(),
    jsonData: vi.fn(),
    downloadFile: vi.fn(),
    downloadSheet: vi.fn(),
  };
  const downloads = { isDocumentDownloading: () => false, downloadDocument: vi.fn() };
  beforeEach(() => {
    vi.clearAllMocks();
    metadata = new Subject();
    rows = new Subject();
    json = new Subject();
    api.details.mockReturnValue(metadata);
    api.rows.mockReturnValue(rows);
    api.jsonData.mockReturnValue(json);
    api.downloadFile.mockReturnValue(of({}));
    api.downloadSheet.mockReturnValue(of({}));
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
      },
    });
    TestBed.configureTestingModule({
      imports: [SpreadsheetViewComponent],
      providers: [
        provideRouter([]),
        { provide: SpreadsheetApiService, useValue: api },
        { provide: BookDownloadService, useValue: downloads },
      ],
    });
  });
  async function flush(
    fixture: ReturnType<typeof TestBed.createComponent<SpreadsheetViewComponent>>,
  ) {
    for (let step = 0; step < 15; step++) await Promise.resolve();
    fixture.detectChanges();
  }
  async function create(mode: 'file' | 'sheets') {
    const fixture = TestBed.createComponent(SpreadsheetViewComponent);
    fixture.componentRef.setInput('file', file);
    fixture.componentRef.setInput('mode', mode);
    fixture.detectChanges();
    await flush(fixture);
    return fixture;
  }

  it('opens View File at the first original-order sheet, renders string cells, and fetches only a bounded page', async () => {
    const fixture = await create('file');
    metadata.next(detail);
    await flush(fixture);
    expect(api.details).toHaveBeenCalledExactlyOnceWith(101);
    expect(api.rows).toHaveBeenCalledExactlyOnceWith(101, 201, 0, 100);
    expect(fixture.nativeElement.querySelector('dialog').classList.contains('file-preview')).toBe(
      true,
    );
    rows.next(rowPage);
    await flush(fixture);
    expect(fixture.nativeElement.textContent).toContain('0012');
    expect(fixture.nativeElement.textContent).toContain('Employee ID');
    expect(
      fixture.nativeElement
        .querySelector('[aria-label="Column 3, blank header"]')
        ?.textContent.trim(),
    ).toBe('');
    const selector = fixture.nativeElement.querySelector('select') as HTMLSelectElement;
    expect(Array.from(selector.options, (option) => option.textContent?.trim())).toEqual([
      '1. Employees',
      '2. Departments',
    ]);
    selector.value = '202';
    selector.dispatchEvent(new Event('change', { bubbles: true }));
    await flush(fixture);
    expect(api.rows).toHaveBeenLastCalledWith(101, 202, 0, 100);
    rows.next({ ...rowPage, totalElements: 1, totalPages: 1 });
    await flush(fixture);
    fixture.componentInstance.downloadFile();
    expect(api.downloadFile).toHaveBeenCalledExactlyOnceWith(101);
    expect(downloads.downloadDocument).toHaveBeenCalledWith(
      'file:101',
      expect.anything(),
      file.fileName,
    );
    fixture.destroy();
  });

  it('shows View Sheet as a file-scoped topic list with separate View/Download and returns from preview to the same list', async () => {
    const fixture = await create('sheets');
    metadata.next(detail);
    await flush(fixture);
    expect(api.rows).not.toHaveBeenCalled();
    expect(fixture.nativeElement.querySelectorAll('[aria-label^="View sheet:"]')).toHaveLength(2);
    const view = fixture.nativeElement.querySelector(
      '[aria-label="View sheet: Departments"]',
    ) as HTMLButtonElement;
    view.click();
    await flush(fixture);
    expect(api.rows).toHaveBeenCalledExactlyOnceWith(101, 202, 0, 100);
    rows.next({ ...rowPage, totalElements: 1, totalPages: 1 });
    await flush(fixture);
    expect(fixture.componentInstance.activeSheetId()).toBe(202);
    fixture.componentInstance.back();
    await flush(fixture);
    expect(fixture.componentInstance.activeSheetId()).toBeNull();
    expect(fixture.nativeElement.querySelectorAll('[aria-label^="View sheet:"]')).toHaveLength(2);
    (
      fixture.nativeElement.querySelector(
        '[aria-label="Download sheet: Departments"]',
      ) as HTMLButtonElement
    ).click();
    expect(api.downloadSheet).toHaveBeenCalledExactlyOnceWith(101, 202);
    expect(downloads.downloadDocument).toHaveBeenCalledWith(
      'sheet:101:202',
      expect.anything(),
      'Payroll_November_Departments.xlsx',
    );
    expect(fixture.nativeElement.textContent).toContain('View JSON data');
    expect(fixture.nativeElement.textContent).not.toMatch(/merge|selected sheets/i);
    fixture.destroy();
  });

  it('paginates row previews and rejects a sheet that does not belong to the displayed file', async () => {
    const fixture = await create('file');
    metadata.next(detail);
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    const next = Array.from(
      fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>,
    ).find((button) => button.textContent?.trim() === 'Next rows')!;
    next.click();
    await flush(fixture);
    expect(api.rows).toHaveBeenLastCalledWith(101, 201, 1, 100);
    rows.next({ ...rowPage, number: 1, rowNumbers: [102] });
    await flush(fixture);
    expect(fixture.nativeElement.textContent).toContain('Page 2 / 12');
    const calls = api.rows.mock.calls.length;
    await fixture.componentInstance.viewSheet({ ...first, sheetId: 999 });
    fixture.componentInstance.downloadSheet({ ...first, sheetId: 999 });
    expect(api.rows).toHaveBeenCalledTimes(calls);
    expect(api.downloadSheet).not.toHaveBeenCalled();
    fixture.destroy();
  });

  it('shows no redundant selector for a CSV and supports an empty/header-only sheet', async () => {
    const fixture = await create('file');
    fixture.componentRef.setInput('file', {
      ...file,
      fileType: 'CSV',
      fileName: 'Empty.csv',
      sheetCount: 1,
    });
    await flush(fixture);
    metadata.next({
      ...file,
      fileType: 'CSV',
      fileName: 'Empty.csv',
      sheetCount: 1,
      sheets: [{ ...first, columnCount: 0, dataRowCount: 0, header: {} }],
    });
    await flush(fixture);
    rows.next({ ...rowPage, rows: [], rowNumbers: [], totalElements: 0, totalPages: 0 });
    await flush(fixture);
    expect(fixture.nativeElement.querySelector('select')).toBeNull();
    expect(fixture.nativeElement.textContent).toContain('This sheet has no data rows.');
    fixture.destroy();
  });

  it('closes and clears private metadata/rows on an identity change and ignores an earlier pending row result', async () => {
    const fixture = await create('file');
    const closed = vi.fn();
    fixture.componentInstance.closed.subscribe(closed);
    metadata.next(detail);
    await flush(fixture);
    expect(fixture.componentInstance.details()).not.toBeNull();
    TestBed.inject(AuthBoundaryService).reset();
    rows.next(rowPage);
    await flush(fixture);
    expect(closed).toHaveBeenCalledOnce();
    expect(fixture.componentInstance.details()).toBeNull();
    expect(fixture.componentInstance.rows()).toBeNull();
    fixture.destroy();
  });

  it.each(['CSV', 'XLSX'])(
    'opens %s reading in place and exits to the same selected sheet and row page',
    async (fileType) => {
      const navigate = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
      const fixture = await create('file');
      metadata.next({ ...detail, fileType });
      await flush(fixture);
      rows.next({ ...rowPage, number: 3 });
      await flush(fixture);
      (fixture.nativeElement.querySelector('.full-page-spreadsheet') as HTMLButtonElement).click();
      await flush(fixture);
      expect(navigate).not.toHaveBeenCalled();
      expect(fixture.componentInstance.readingOpen()).toBe(true);
      expect(api.jsonData).toHaveBeenCalledExactlyOnceWith(101, undefined);
      const exit = Array.from(
        fixture.nativeElement.querySelectorAll(
          'app-spreadsheet-reader button',
        ) as NodeListOf<HTMLButtonElement>,
      ).find((button) => button.textContent?.trim() === 'Exit')!;
      exit.click();
      await flush(fixture);
      expect(fixture.componentInstance.readingOpen()).toBe(false);
      expect(fixture.componentInstance.activeSheetId()).toBe(201);
      expect(fixture.componentInstance.rows()?.number).toBe(3);
      expect(api.rows).toHaveBeenCalledTimes(1);
      fixture.destroy();
    },
  );

  it.each(['CSV', 'XLS', 'XLSX'])(
    'opens %s file JSON from the API independently of its visible worksheet/page and closes without changing the viewer',
    async (fileType) => {
      const fixture = await create('file');
      const closed = vi.fn();
      fixture.componentInstance.closed.subscribe(closed);
      const navigate = vi.spyOn(TestBed.inject(Router), 'navigate');
      metadata.next({ ...detail, fileType });
      await flush(fixture);
      rows.next({ ...rowPage, number: 3 });
      await flush(fixture);
      const originalRows = fixture.componentInstance.rows();
      const table = fixture.nativeElement.querySelector('.sheet-table') as HTMLElement;
      table.scrollTop = 140;
      table.scrollLeft = 90;
      const trigger = fixture.nativeElement.querySelector('.view-json-data') as HTMLButtonElement;
      trigger.focus();
      trigger.click();
      await flush(fixture);
      const popup = fixture.nativeElement.querySelector('.json-dialog') as HTMLDialogElement;
      expect(popup.open).toBe(true);
      expect(popup.textContent).toContain('Loading stored JSON data');
      expect(popup.querySelector('h2')?.textContent).toBe(file.fileName);
      void fixture.componentInstance.openJson();
      expect(api.jsonData).toHaveBeenCalledExactlyOnceWith(101, undefined);
      const stored = {
        fileId: 101,
        sheets: [
          {
            sheetId: 201,
            rows: [{ rowNumber: 1201, payload: { column_1: 'API_ONLY', column_2: null } }],
          },
          { sheetId: 202, rows: [{ rowNumber: 2, payload: { column_1: 'Second sheet' } }] },
        ],
      };
      json.next(JSON.stringify(stored));
      await flush(fixture);
      const shown = popup.querySelector('pre')!.textContent!;
      expect(shown).toContain('\n  "fileId": 101');
      expect(shown).toContain('API_ONLY');
      expect(shown).not.toContain('0012');
      expect(JSON.parse(shown)).toEqual(stored);
      (popup.querySelector('button') as HTMLButtonElement).click();
      popup.dispatchEvent(new Event('close', { bubbles: true }));
      await flush(fixture);
      expect(popup.open).toBe(false);
      expect(
        (fixture.nativeElement.querySelector('.spreadsheet-dialog') as HTMLDialogElement).open,
      ).toBe(true);
      expect(closed).not.toHaveBeenCalled();
      expect(navigate).not.toHaveBeenCalled();
      expect(fixture.componentInstance.rows()).toBe(originalRows);
      expect(fixture.componentInstance.activeSheetId()).toBe(201);
      expect(api.rows).toHaveBeenCalledTimes(1);
      expect(fixture.nativeElement.querySelector('.sheet-table')).toBe(table);
      expect(table.scrollTop).toBe(140);
      expect(table.scrollLeft).toBe(90);
      expect(document.activeElement).toBe(trigger);
      fixture.destroy();
    },
  );

  it('uses sheet-only stored JSON after selecting a sheet from View Sheet and preserves that scope in Full Page', async () => {
    const navigate = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    const fixture = await create('sheets');
    metadata.next(detail);
    await flush(fixture);
    void fixture.componentInstance.viewSheet(second);
    await flush(fixture);
    rows.next({ ...rowPage, totalElements: 1, totalPages: 1 });
    await flush(fixture);
    void fixture.componentInstance.openJson();
    expect(api.jsonData).toHaveBeenCalledExactlyOnceWith(101, 202);
    json.next('{"sheetId":202,"rows":[{"rowNumber":2,"payload":{"column_1":"Department"}}]}');
    await flush(fixture);
    expect(fixture.componentInstance.jsonTitle()).toContain(second.sheetName);
    fixture.componentInstance.closeJson();
    fixture.componentInstance.openFullPage();
    await flush(fixture);
    expect(navigate).not.toHaveBeenCalled();
    expect(fixture.componentInstance.readingTarget()?.sheetId).toBe(202);
    expect(api.jsonData).toHaveBeenLastCalledWith(101, 202);
    fixture.destroy();
  });

  it('retains file JSON scope when the workbook dropdown selects another preview sheet', async () => {
    const fixture = await create('file');
    metadata.next(detail);
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    void fixture.componentInstance.viewSheet(second);
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    void fixture.componentInstance.openJson();
    expect(api.jsonData).toHaveBeenCalledExactlyOnceWith(101, undefined);
    fixture.destroy();
  });

  it('shows an empty stored-row status while retaining API metadata, then shows errors and supports retry inside the popup', async () => {
    const fixture = await create('file');
    metadata.next(detail);
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    void fixture.componentInstance.openJson();
    json.next('{"fileId":101,"sheets":[{"header":{"column_1":"Name"},"rows":[]}]}');
    await flush(fixture);
    const popup = fixture.nativeElement.querySelector('.json-dialog') as HTMLDialogElement;
    expect(popup.textContent).toContain('No stored data rows were returned');
    expect(popup.querySelector('pre')?.textContent).toContain('"header"');
    fixture.componentInstance.closeJson();
    json = new Subject();
    api.jsonData.mockReturnValue(json);
    void fixture.componentInstance.openJson();
    json.error(
      new HttpErrorResponse({ status: 403, error: '{"message":"Stored JSON unavailable"}' }),
    );
    await flush(fixture);
    expect(popup.querySelector('[role="alert"]')?.textContent).toContain('Stored JSON unavailable');
    expect(popup.querySelector('[role="alert"]')?.textContent).not.toContain('{"message"');
    expect(popup.open).toBe(true);
    json = new Subject();
    api.jsonData.mockReturnValue(json);
    (popup.querySelector('[role="alert"] button') as HTMLButtonElement).click();
    await flush(fixture);
    json.next('{"rows":[{"value":true}]}');
    await flush(fixture);
    expect(popup.querySelector('[role="alert"]')).toBeNull();
    expect(popup.querySelector('pre')?.textContent).toContain('true');
    fixture.destroy();
  });

  it('ignores closed and superseded JSON responses and isolates child Escape from the parent dialog', async () => {
    const fixture = await create('sheets');
    metadata.next(detail);
    await flush(fixture);
    void fixture.componentInstance.viewSheet(first);
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    const stale = json;
    void fixture.componentInstance.openJson();
    const popup = fixture.nativeElement.querySelector('.json-dialog') as HTMLDialogElement;
    popup.dispatchEvent(new Event('cancel', { bubbles: true, cancelable: true }));
    await flush(fixture);
    expect(fixture.componentInstance.jsonOpen()).toBe(false);
    expect(fixture.componentInstance.details()).not.toBeNull();
    expect(stale.observed).toBe(false);
    void fixture.componentInstance.viewSheet(second);
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    json = new Subject();
    api.jsonData.mockReturnValue(json);
    void fixture.componentInstance.openJson();
    stale.next('{"rows":[{"value":"stale first sheet"}]}');
    json.next('{"sheetId":202,"rows":[{"value":"new second sheet"}]}');
    await flush(fixture);
    expect(popup.open).toBe(true);
    expect(popup.textContent).not.toContain('stale first sheet');
    expect(popup.querySelector('pre')?.textContent).toContain('new second sheet');
    expect(fixture.componentInstance.jsonTitle()).toContain(second.sheetName);
    fixture.destroy();
  });

  it('cancels a pending JSON response on file or identity changes', async () => {
    const fixture = await create('file');
    metadata.next(detail);
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    const previous = json;
    void fixture.componentInstance.openJson();
    fixture.componentRef.setInput('file', { ...file, fileId: 102, fileName: 'Other.csv' });
    await flush(fixture);
    previous.next('{"fileId":101,"rows":["late"]}');
    expect(previous.observed).toBe(false);
    expect(fixture.componentInstance.jsonOpen()).toBe(false);
    metadata.next({ ...detail, fileId: 102, fileName: 'Other.csv' });
    await flush(fixture);
    rows.next(rowPage);
    await flush(fixture);
    json = new Subject();
    api.jsonData.mockReturnValue(json);
    void fixture.componentInstance.openJson();
    TestBed.inject(AuthBoundaryService).reset();
    json.next('{"rows":["late after sign out"]}');
    await flush(fixture);
    expect(json.observed).toBe(false);
    expect(fixture.componentInstance.jsonOpen()).toBe(false);
    expect(fixture.componentInstance.jsonText()).toBe('');
    fixture.destroy();
  });

  it('does not replace an invalid requested sheet with a different worksheet', async () => {
    const fixture = TestBed.createComponent(SpreadsheetViewComponent);
    fixture.componentRef.setInput('file', file);
    fixture.componentRef.setInput('initialJsonScope', 'sheet');
    fixture.componentRef.setInput('initialSheetId', 999);
    fixture.detectChanges();
    await flush(fixture);
    metadata.next(detail);
    await flush(fixture);
    expect(fixture.componentInstance.error()).toContain('does not belong');
    expect(api.rows).not.toHaveBeenCalled();
    void fixture.componentInstance.openJson();
    expect(api.jsonData).not.toHaveBeenCalled();
    fixture.destroy();
  });

  it('uses the application page area without modal scroll locking and restores the requested sheet/page', async () => {
    const modal = vi.spyOn(HTMLDialogElement.prototype, 'showModal');
    const fixture = TestBed.createComponent(SpreadsheetViewComponent);
    fixture.componentRef.setInput('file', file);
    fixture.componentRef.setInput('pageView', true);
    fixture.componentRef.setInput('initialSheetId', 202);
    fixture.componentRef.setInput('initialRowPage', 2);
    fixture.detectChanges();
    await flush(fixture);
    metadata.next(detail);
    await flush(fixture);
    expect(api.rows).toHaveBeenCalledExactlyOnceWith(101, 202, 2, 100);
    expect(modal).not.toHaveBeenCalled();
    expect(fixture.nativeElement.querySelector('dialog').classList.contains('route-view')).toBe(
      true,
    );
    expect(fixture.nativeElement.querySelector('.full-page-spreadsheet')).not.toBeNull();
    fixture.destroy();
  });
});
