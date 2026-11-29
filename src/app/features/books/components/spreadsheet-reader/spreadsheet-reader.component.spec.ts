import { HttpErrorResponse } from '@angular/common/http';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Subject } from 'rxjs';
import { AuthBoundaryService } from '../../../user/services/auth-boundary.service';
import { SpreadsheetApiService } from '../../data-access/spreadsheet-api.service';
import { SpreadsheetFile } from '../../models/spreadsheet.models';
import { SpreadsheetReaderComponent } from './spreadsheet-reader.component';

const file: SpreadsheetFile = {
  fileId: 101,
  uploadId: 7,
  fileName: 'Ledger.xlsx',
  fileType: 'XLSX',
  sheetCount: 2,
  uploadedAt: '2026-11-29T12:00:00Z',
  createdBy: 42,
  createdByName: 'Uploader',
};
function sheet(sheetId = 201, sheetIndex = 1, sheetName = 'Entries', count = 31) {
  return {
    fileId: 101,
    fileName: file.fileName,
    sheetCount: 2,
    sheetId,
    sheetIndex,
    sheetName,
    columnCount: 2,
    dataRowCount: count,
    uploadedAt: file.uploadedAt,
    createdBy: 42,
    header: { column_1: 'Code', column_2: 'Value' },
    rows: Array.from({ length: count }, (_, index) => ({
      rowNumber: index + 2,
      payload: { column_1: `Record ${index + 1}`, column_2: index === 0 ? '0012' : null },
    })),
  };
}
function workbook(sheets = [sheet(), sheet(202, 2, 'Summary', 1)]) {
  return { fileId: 101, fileName: file.fileName, sheetCount: sheets.length, sheets };
}
function button(host: HTMLElement, label: string): HTMLButtonElement {
  const found = Array.from(host.querySelectorAll('button')).find(
    (item) => item.textContent?.trim() === label,
  );
  if (!found) throw new Error(`Missing button: ${label}`);
  return found;
}
async function render(fixture: ComponentFixture<SpreadsheetReaderComponent>) {
  for (let tick = 0; tick < 12; tick++) await Promise.resolve();
  fixture.detectChanges();
}
function visibleRows(host: HTMLElement): number[] {
  return Array.from(host.querySelectorAll('[data-record-row]'), (row) =>
    Number(row.getAttribute('data-record-row')),
  );
}

describe('Spreadsheet full-page reader', () => {
  const api = { jsonData: vi.fn() };
  let response: Subject<string>;
  let originalWidth: number;
  beforeEach(() => {
    response = new Subject<string>();
    api.jsonData.mockReset().mockReturnValue(response);
    originalWidth = window.innerWidth;
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: 600 });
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
    TestBed.configureTestingModule({
      imports: [SpreadsheetReaderComponent],
      providers: [{ provide: SpreadsheetApiService, useValue: api }],
    });
  });
  afterEach(() => {
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: originalWidth });
  });
  async function create(selected: number | null = null, chosenFile = file) {
    const fixture = TestBed.createComponent(SpreadsheetReaderComponent);
    fixture.componentRef.setInput('file', chosenFile);
    fixture.componentRef.setInput('sheetId', selected);
    fixture.detectChanges();
    await render(fixture);
    return fixture;
  }

  it('opens an immersive cover with the actual filename and all original-order sheet names', async () => {
    const fixture = await create();
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector<HTMLDialogElement>('[data-immersive-reader]')!.open).toBe(true);
    expect(host.textContent).toContain('Opening Ledger.xlsx');
    expect(api.jsonData).toHaveBeenCalledExactlyOnceWith(101, undefined);
    response.next(JSON.stringify(workbook([sheet(202, 2, 'Summary', 1), sheet()])));
    await render(fixture);
    expect(host.querySelector('.book-cover h1')!.textContent).toBe('Ledger.xlsx');
    expect(
      Array.from(host.querySelectorAll('.book-cover li'), (item) => item.textContent?.trim()),
    ).toEqual(['Entries', 'Summary']);
    expect(host.querySelectorAll('.reader-page')).toHaveLength(0);
    expect(Array.from(host.querySelectorAll('button'), (item) => item.textContent?.trim())).toEqual(
      ['Exit', 'Single Page', 'Previous', 'Next'],
    );
    expect(button(host, 'Previous').disabled).toBe(true);
    button(host, 'Single Page').click();
    await render(fixture);
    expect(host.querySelectorAll('.book-cover')).toHaveLength(1);
    expect(host.querySelectorAll('.reader-page')).toHaveLength(0);
    fixture.destroy();
  });

  it('presents 31 records as 15, 15 and 1 while Previous returns through the cover', async () => {
    const fixture = await create(201);
    response.next(JSON.stringify(sheet()));
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    for (const expected of [
      Array.from({ length: 15 }, (_, i) => i + 2),
      Array.from({ length: 15 }, (_, i) => i + 17),
      [32],
    ]) {
      button(host, 'Next').click();
      await render(fixture);
      expect(visibleRows(host)).toEqual(expected);
      expect(host.querySelectorAll('thead tr')).toHaveLength(1);
      expect(host.querySelector('.page-heading h2')!.textContent).toBe('Entries');
    }
    expect(button(host, 'Next').disabled).toBe(true);
    expect(host.textContent).toContain('Records 31–31');
    button(host, 'Previous').click();
    await render(fixture);
    expect(visibleRows(host)[0]).toBe(17);
    button(host, 'Previous').click();
    await render(fixture);
    expect(visibleRows(host)[0]).toBe(2);
    expect(host.textContent).toContain('0012');
    expect(host.querySelectorAll('[aria-label="Empty cell"]')).toHaveLength(14);
    button(host, 'Previous').click();
    await render(fixture);
    expect(host.querySelector('.book-cover')).not.toBeNull();
    fixture.destroy();
  });

  it('shows 30 records per full spread and an odd last page once', async () => {
    const fixture = await create(201);
    response.next(JSON.stringify(sheet()));
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'Single Page').click();
    button(host, 'Next').click();
    await render(fixture);
    expect(host.querySelectorAll('.reader-page')).toHaveLength(2);
    expect(visibleRows(host)).toEqual(Array.from({ length: 30 }, (_, i) => i + 2));
    expect(host.textContent).toContain('Pages 1–2 of 3');
    button(host, 'Next').click();
    await render(fixture);
    expect(host.querySelectorAll('.reader-page')).toHaveLength(1);
    expect(visibleRows(host)).toEqual([32]);
    expect(button(host, 'Next').disabled).toBe(true);
    button(host, 'Previous').click();
    await render(fixture);
    expect(visibleRows(host)).toHaveLength(30);
    button(host, 'Previous').click();
    await render(fixture);
    expect(host.querySelector('.book-cover')).not.toBeNull();
    fixture.destroy();
  });

  it('keeps the current page when switching modes and traverses the partial leading spread without duplicate records', async () => {
    const fixture = await create(201);
    response.next(JSON.stringify(sheet(201, 1, 'Entries', 61)));
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'Next').click();
    button(host, 'Next').click();
    await render(fixture);
    expect(visibleRows(host)[0]).toBe(17);
    button(host, 'Single Page').click();
    await render(fixture);
    expect(
      Array.from(host.querySelectorAll('.reader-page'), (item) =>
        item.getAttribute('data-page-number'),
      ),
    ).toEqual(['2', '3']);
    button(host, 'Next').click();
    await render(fixture);
    expect(visibleRows(host)[0]).toBe(47);
    button(host, 'Previous').click();
    await render(fixture);
    expect(visibleRows(host)[0]).toBe(17);
    button(host, 'Previous').click();
    await render(fixture);
    expect(visibleRows(host)).toEqual(Array.from({ length: 15 }, (_, i) => i + 2));
    button(host, 'Next').click();
    await render(fixture);
    button(host, 'Double Page').click();
    await render(fixture);
    expect(host.querySelectorAll('.reader-page')).toHaveLength(1);
    expect(visibleRows(host)[0]).toBe(17);
    fixture.destroy();
  });

  it('finishes each sheet on a separate page before the following sheet', async () => {
    const fixture = await create();
    response.next(
      JSON.stringify(workbook([sheet(201, 1, 'Entries', 16), sheet(202, 2, 'Summary', 2)])),
    );
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'Next').click();
    await render(fixture);
    button(host, 'Next').click();
    await render(fixture);
    expect(visibleRows(host)).toEqual([17]);
    expect(host.querySelector('.page-heading h2')!.textContent).toBe('Entries');
    button(host, 'Next').click();
    await render(fixture);
    expect(visibleRows(host)).toEqual([2, 3]);
    expect(host.querySelector('.page-heading h2')!.textContent).toBe('Summary');
    expect(host.textContent).toContain('Sheet page 1 / 1');
    fixture.destroy();
  });

  it.each(['CSV', 'XLS', 'XLSX'])(
    'reads only the requested sheet for %s and uses its actual metadata',
    async (fileType) => {
      const fileName = `Actual.${fileType.toLowerCase()}`;
      const fixture = await create(202, { ...file, fileType, fileName });
      response.next(JSON.stringify({ ...sheet(202, 2, 'Stored sheet name', 1), fileName }));
      await render(fixture);
      const host: HTMLElement = fixture.nativeElement;
      expect(api.jsonData).toHaveBeenCalledExactlyOnceWith(101, 202);
      expect(host.querySelector('.book-cover h1')!.textContent).toBe(fileName);
      expect(
        Array.from(host.querySelectorAll('.book-cover li'), (item) => item.textContent?.trim()),
      ).toEqual(['Stored sheet name']);
      button(host, 'Next').click();
      await render(fixture);
      expect(visibleRows(host)).toEqual([2]);
      fixture.destroy();
    },
  );

  it('identifies empty sheets on the cover without creating records or data pages', async () => {
    const fixture = await create();
    response.next(JSON.stringify(workbook([sheet(201, 1, 'Empty', 0)])));
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('.book-cover')!.textContent).toContain('Empty — No records');
    expect(host.textContent).toContain('No data records are available');
    expect(host.querySelectorAll('[data-record-row]')).toHaveLength(0);
    expect(button(host, 'Next').disabled).toBe(true);
    fixture.destroy();
  });

  it('shows an empty file on the cover without inventing a sheet', async () => {
    const fixture = await create();
    response.next(JSON.stringify(workbook([])));
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('.book-cover')!.textContent).toContain(
      'No worksheets are available.',
    );
    expect(host.textContent).toContain('No data records are available');
    expect(button(host, 'Next').disabled).toBe(true);
    fixture.destroy();
  });

  it('keeps every wide-table column and its full values in a horizontally scrollable paper', async () => {
    const fixture = await create(201);
    const header = Object.fromEntries(
      Array.from({ length: 30 }, (_, i) => [`column_${i + 1}`, `Header ${i + 1}`]),
    );
    const payload = Object.fromEntries(
      Array.from({ length: 30 }, (_, i) => [`column_${i + 1}`, `Cell ${i + 1}`]),
    );
    header['column_1'] = '  First header  ';
    payload['column_1'] = '  First line\nSecond line  ';
    response.next(
      JSON.stringify({
        ...sheet(201, 1, 'Wide sheet', 1),
        columnCount: 30,
        header,
        rows: [{ rowNumber: 2, payload }],
      }),
    );
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'Next').click();
    await render(fixture);
    expect(host.querySelectorAll('thead th')).toHaveLength(31);
    expect(host.querySelectorAll('tbody td')).toHaveLength(30);
    expect(host.querySelector('tbody td:last-child')!.textContent).toBe('Cell 30');
    expect(host.querySelector('tbody td')!.textContent).toBe('  First line\nSecond line  ');
    expect(host.querySelector('thead th:nth-child(2)')!.textContent).toBe('  First header  ');
    expect(host.querySelector<HTMLTableElement>('table')!.style.width).toBe('334rem');
    expect(host.querySelector('.page-table')!.getAttribute('tabindex')).toBe('0');
    fixture.destroy();
  });

  it('displays a readable API error and retries the same full dataset scope', async () => {
    const fixture = await create(201);
    response.error(
      new HttpErrorResponse({
        status: 503,
        error: JSON.stringify({ message: 'Stored rows are temporarily unavailable.' }),
      }),
    );
    await render(fixture);
    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('[role="alert"]')!.textContent).toContain(
      'Stored rows are temporarily unavailable.',
    );
    expect(host.textContent).not.toContain('{"message"');
    const retry = new Subject<string>();
    api.jsonData.mockReturnValue(retry);
    button(host, 'Try again').click();
    retry.next(JSON.stringify(sheet()));
    await render(fixture);
    expect(api.jsonData).toHaveBeenLastCalledWith(101, 201);
    expect(host.querySelector('.book-cover')).not.toBeNull();
    fixture.destroy();
  });

  it('cancels a pending response on Exit and emits completion only once', async () => {
    const fixture = await create();
    const exited = vi.fn();
    fixture.componentInstance.exited.subscribe(exited);
    const host: HTMLElement = fixture.nativeElement;
    button(host, 'Exit').click();
    response.next(JSON.stringify(workbook()));
    await render(fixture);
    expect(response.observed).toBe(false);
    expect(exited).toHaveBeenCalledOnce();
    expect(host.querySelector<HTMLDialogElement>('dialog')!.open).toBe(false);
    expect(host.querySelector('.book-cover')).toBeNull();
    fixture.componentInstance.exit();
    expect(exited).toHaveBeenCalledOnce();
    fixture.destroy();
  });

  it('closes on account change and suppresses a late response', async () => {
    const fixture = await create();
    const exited = vi.fn();
    fixture.componentInstance.exited.subscribe(exited);
    TestBed.inject(AuthBoundaryService).reset();
    response.next(JSON.stringify(workbook()));
    await render(fixture);
    expect(exited).toHaveBeenCalledOnce();
    expect(fixture.componentInstance.readingDocument()).toBeNull();
    expect(response.observed).toBe(false);
    fixture.destroy();
  });

  it('uses a separate request generation when the selected file changes', async () => {
    const fixture = await create();
    const newer = new Subject<string>();
    api.jsonData.mockReturnValue(newer);
    fixture.componentRef.setInput('file', { ...file, fileId: 102, fileName: 'Other.xlsx' });
    await render(fixture);
    response.next(JSON.stringify(workbook()));
    expect(fixture.componentInstance.readingDocument()).toBeNull();
    const nextSheet = { ...sheet(), fileId: 102, fileName: 'Other.xlsx', sheetCount: 1 };
    newer.next(
      JSON.stringify({ fileId: 102, fileName: 'Other.xlsx', sheetCount: 1, sheets: [nextSheet] }),
    );
    await render(fixture);
    expect(api.jsonData).toHaveBeenLastCalledWith(102, undefined);
    expect(fixture.nativeElement.querySelector('.book-cover h1').textContent).toBe('Other.xlsx');
    fixture.destroy();
  });

  it('uses Escape as Exit without letting the native cancel event close a parent dialog', async () => {
    const fixture = await create();
    const exited = vi.fn();
    fixture.componentInstance.exited.subscribe(exited);
    const event = new Event('cancel', { bubbles: true, cancelable: true });
    const parentCancel = vi.fn();
    fixture.nativeElement.addEventListener('cancel', parentCancel);
    fixture.nativeElement.querySelector('dialog').dispatchEvent(event);
    await render(fixture);
    expect(event.defaultPrevented).toBe(true);
    expect(parentCancel).not.toHaveBeenCalled();
    expect(exited).toHaveBeenCalledOnce();
    fixture.destroy();
  });
});
