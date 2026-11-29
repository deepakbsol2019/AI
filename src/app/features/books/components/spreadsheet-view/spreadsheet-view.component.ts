import { DOCUMENT } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  Injector,
  inject,
  input,
  OnDestroy,
  output,
  signal,
  untracked,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { firstValueFrom, Subject, takeUntil } from 'rxjs';
import { ViewerDatePipe } from '../../../../shared/pipes/viewer-date.pipe';
import { NotificationOutletComponent } from '../../../../shared/ui/notification-outlet.component';
import { apiErrorMessage } from '../../../../shared/utils/api-error';
import { lockLibraryScroll } from '../../../../shared/utils/scroll-lock';
import { AuthBoundaryService } from '../../../user/services/auth-boundary.service';
import { BookDownloadService } from '../../data-access/book-download.service';
import { SpreadsheetApiService } from '../../data-access/spreadsheet-api.service';
import { SpreadsheetReaderComponent } from '../spreadsheet-reader/spreadsheet-reader.component';
import {
  SpreadsheetDetails,
  SpreadsheetFile,
  SpreadsheetRowsPage,
  SpreadsheetSheet,
} from '../../models/spreadsheet.models';
import { formatStoredJson } from './stored-json';

@Component({
  selector: 'app-spreadsheet-view',
  imports: [ViewerDatePipe, NotificationOutletComponent, SpreadsheetReaderComponent],
  templateUrl: './spreadsheet-view.component.html',
  styleUrl: './spreadsheet-view.component.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SpreadsheetViewComponent implements OnDestroy {
  readonly file = input.required<SpreadsheetFile>();
  readonly mode = input<'file' | 'sheets'>('file');
  readonly pageView = input(false);
  readonly initialSheetId = input<number | null>(null);
  readonly initialRowPage = input(0);
  readonly initialJsonScope = input<'file' | 'sheet'>('file');
  readonly startReading = input(false);
  readonly closed = output<void>();
  readonly downloads = inject(BookDownloadService);
  private readonly api = inject(SpreadsheetApiService);
  private readonly boundary = inject(AuthBoundaryService);
  private readonly destroy = inject(DestroyRef);
  private readonly document = inject(DOCUMENT);
  private readonly injector = inject(Injector);
  private readonly dialog = viewChild<ElementRef<HTMLDialogElement>>('sheetDialog');
  private readonly jsonDialog = viewChild<ElementRef<HTMLDialogElement>>('jsonDialog');
  readonly details = signal<SpreadsheetDetails | null>(null);
  readonly loading = signal(true);
  readonly error = signal<string | null>(null);
  readonly activeSheetId = signal<number | null>(null);
  readonly rows = signal<SpreadsheetRowsPage | null>(null);
  readonly rowsLoading = signal(false);
  readonly rowsError = signal<string | null>(null);
  readonly jsonOpen = signal(false);
  readonly jsonLoading = signal(false);
  readonly jsonText = signal('');
  readonly jsonEmpty = signal(false);
  readonly jsonError = signal<string | null>(null);
  readonly jsonTitle = signal('');
  readonly readingTarget = signal<{ file: SpreadsheetFile; sheetId: number | null } | null>(null);
  readonly readingOpen = computed(() => this.readingTarget() !== null);
  readonly jsonScope = computed<'file' | 'sheet'>(() =>
    this.initialJsonScope() === 'sheet' ||
    (this.mode() === 'sheets' && this.activeSheetId() !== null)
      ? 'sheet'
      : 'file',
  );
  readonly activeSheet = computed(
    () => this.details()?.sheets.find((sheet) => sheet.sheetId === this.activeSheetId()) || null,
  );
  readonly columns = computed(() =>
    Array.from(
      { length: this.activeSheet()?.columnCount || 0 },
      (_, index) => `column_${index + 1}`,
    ),
  );
  readonly displayFile = computed(() => this.details() || this.file());
  readonly tableWidth = computed(() => `${Math.max(1, this.columns().length + 1) * 180}px`);
  private generation = 0;
  private rowGeneration = 0;
  private readonly cancelMetadata = new Subject<void>();
  private readonly cancelRows = new Subject<void>();
  private readonly cancelJson = new Subject<void>();
  private jsonGeneration = 0;
  private jsonRequestKey = '';
  private jsonReturnFocus: HTMLElement | null = null;
  private jsonScroll: { element: HTMLElement; top: number; left: number }[] = [];
  private releaseJsonScroll: (() => void) | null = null;
  private readingGeneration = 0;
  private readingReturnFocus: HTMLElement | null = null;
  private readingScroll: { element: HTMLElement; top: number; left: number }[] = [];
  private finished = false;
  private releaseScroll: (() => void) | null = null;

  constructor() {
    effect(() => {
      const fileId = this.file().fileId;
      this.mode();
      this.initialSheetId();
      this.initialRowPage();
      this.initialJsonScope();
      this.startReading();
      untracked(() => void this.load(fileId));
    });
    this.boundary.resets.pipe(takeUntilDestroyed()).subscribe(() => this.close());
    afterNextRender(() => {
      if (this.finished) return;
      if (!this.pageView()) {
        this.releaseScroll = lockLibraryScroll(this.document);
        this.dialog()?.nativeElement.showModal();
      }
    });
  }

  async load(fileId = this.file().fileId): Promise<void> {
    this.closeReading(false);
    this.closeJson();
    const generation = ++this.generation;
    ++this.rowGeneration;
    this.cancelMetadata.next();
    this.cancelRows.next();
    this.details.set(null);
    this.rows.set(null);
    this.activeSheetId.set(null);
    this.loading.set(true);
    this.error.set(null);
    try {
      const details = await firstValueFrom(
        this.api
          .details(fileId)
          .pipe(
            takeUntil(this.cancelMetadata),
            takeUntil(this.boundary.resets),
            takeUntilDestroyed(this.destroy),
          ),
      );
      if (this.finished || generation !== this.generation) return;
      this.details.set({
        ...details,
        sheets: [...details.sheets].sort((a, b) => a.sheetIndex - b.sheetIndex),
      });
      if (
        this.initialSheetId() !== null &&
        !this.details()!.sheets.some((sheet) => sheet.sheetId === this.initialSheetId())
      )
        throw new Error('The requested worksheet does not belong to this file.');
      if (this.initialJsonScope() === 'sheet' && this.initialSheetId() === null)
        throw new Error('Choose a worksheet before viewing sheet JSON data.');
      if (this.mode() === 'file' && this.details()!.sheets.length) {
        const selected =
          this.details()!.sheets.find((sheet) => sheet.sheetId === this.initialSheetId()) ||
          this.details()!.sheets[0];
        this.activeSheetId.set(selected.sheetId);
        await this.loadRows(this.initialRowPage());
      }
    } catch (error) {
      const message = await apiErrorMessage(error);
      if (!this.finished && generation === this.generation) this.error.set(message);
    } finally {
      if (!this.finished && generation === this.generation) {
        this.loading.set(false);
        if (this.startReading() && !this.error()) this.openFullPage();
      }
    }
  }

  async viewSheet(sheet: SpreadsheetSheet): Promise<void> {
    if (!this.details()?.sheets.some((item) => item.sheetId === sheet.sheetId)) return;
    this.closeReading(false);
    this.closeJson();
    this.activeSheetId.set(sheet.sheetId);
    await this.loadRows(0);
  }

  async loadRows(page = 0): Promise<void> {
    const sheetId = this.activeSheetId();
    if (sheetId === null || page < 0) return;
    const generation = ++this.rowGeneration;
    this.cancelRows.next();
    this.rowsLoading.set(true);
    this.rowsError.set(null);
    this.rows.set(null);
    try {
      const rows = await firstValueFrom(
        this.api
          .rows(this.file().fileId, sheetId, page, 100)
          .pipe(
            takeUntil(this.cancelRows),
            takeUntil(this.boundary.resets),
            takeUntilDestroyed(this.destroy),
          ),
      );
      if (!this.finished && generation === this.rowGeneration) this.rows.set(rows);
    } catch (error) {
      const message = await apiErrorMessage(error);
      if (!this.finished && generation === this.rowGeneration) this.rowsError.set(message);
    } finally {
      if (generation === this.rowGeneration) this.rowsLoading.set(false);
    }
  }

  selectSheet(event: Event): void {
    const id = Number((event.target as HTMLSelectElement).value);
    const sheet = this.details()?.sheets.find((item) => item.sheetId === id);
    if (sheet) void this.viewSheet(sheet);
  }

  back(): void {
    if (this.readingOpen()) {
      this.exitFullPage();
      return;
    }
    this.closeJson();
    if (this.mode() === 'sheets' && this.activeSheetId() !== null) {
      ++this.rowGeneration;
      this.cancelRows.next();
      this.activeSheetId.set(null);
      this.rows.set(null);
      this.rowsError.set(null);
      this.rowsLoading.set(false);
    } else this.close();
  }

  downloadFile(): void {
    const file = this.displayFile();
    this.downloads.downloadDocument(
      `file:${file.fileId}`,
      this.api.downloadFile(file.fileId),
      file.fileName,
    );
  }

  downloadSheet(sheet: SpreadsheetSheet): void {
    const file = this.displayFile();
    if (!this.details()?.sheets.some((item) => item.sheetId === sheet.sheetId)) return;
    const base = file.fileName.replace(/\.[^.]+$/, '');
    const extension = file.fileType === 'CSV' ? 'csv' : 'xlsx';
    this.downloads.downloadDocument(
      `sheet:${file.fileId}:${sheet.sheetId}`,
      this.api.downloadSheet(file.fileId, sheet.sheetId),
      `${base}_${sheet.sheetName}.${extension}`,
    );
  }

  openFullPage(): void {
    if (this.finished || this.readingOpen() || this.loading() || !this.details() || this.error())
      return;
    const sheetId = this.jsonScope() === 'sheet' ? this.activeSheetId() : null;
    if (this.jsonScope() === 'sheet' && sheetId === null) return;
    this.closeJson();
    ++this.readingGeneration;
    this.readingReturnFocus =
      this.document.activeElement instanceof HTMLElement ? this.document.activeElement : null;
    this.readingScroll = Array.from(
      this.dialog()?.nativeElement.querySelectorAll<HTMLElement>('.sheet-content, .sheet-table') ||
        [],
      (element) => ({ element, top: element.scrollTop, left: element.scrollLeft }),
    );
    this.readingTarget.set({ file: this.displayFile(), sheetId });
  }

  exitFullPage(): void {
    this.closeReading(true);
  }

  private closeReading(restore: boolean): void {
    const generation = ++this.readingGeneration;
    const opener = this.readingReturnFocus;
    const positions = this.readingScroll;
    this.readingReturnFocus = null;
    this.readingScroll = [];
    this.readingTarget.set(null);
    if (!restore || this.finished) return;
    afterNextRender(
      () => {
        if (this.finished || generation !== this.readingGeneration || this.readingOpen()) return;
        const focus = opener?.isConnected
          ? opener
          : this.dialog()?.nativeElement.querySelector<HTMLButtonElement>('.full-page-spreadsheet');
        focus?.focus({ preventScroll: true });
        for (const { element, top, left } of positions) {
          if (!element.isConnected) continue;
          element.scrollTop = top;
          element.scrollLeft = left;
        }
      },
      { injector: this.injector },
    );
  }

  async openJson(): Promise<void> {
    if (
      this.finished ||
      this.readingOpen() ||
      this.loading() ||
      !this.details() ||
      this.error() ||
      this.jsonLoading()
    )
      return;
    const file = this.displayFile();
    const sheet = this.jsonScope() === 'sheet' ? this.activeSheet() : null;
    if (file.fileId !== this.file().fileId || (this.jsonScope() === 'sheet' && !sheet)) return;
    const generation = ++this.jsonGeneration;
    this.jsonRequestKey = this.jsonTargetKey();
    this.cancelJson.next();
    if (!this.jsonOpen())
      this.jsonReturnFocus =
        this.document.activeElement instanceof HTMLElement ? this.document.activeElement : null;
    this.jsonTitle.set(sheet ? `${file.fileName} — ${sheet.sheetName}` : file.fileName);
    this.jsonText.set('');
    this.jsonError.set(null);
    this.jsonEmpty.set(false);
    this.jsonLoading.set(true);
    this.jsonOpen.set(true);
    const dialog = this.jsonDialog()?.nativeElement;
    if (!dialog?.open) {
      this.jsonScroll = Array.from(
        this.dialog()?.nativeElement.querySelectorAll<HTMLElement>(
          '.sheet-content, .sheet-table',
        ) || [],
        (element) => ({ element, top: element.scrollTop, left: element.scrollLeft }),
      );
      this.releaseJsonScroll = lockLibraryScroll(this.document);
      dialog?.showModal();
    }
    try {
      const raw = await firstValueFrom(
        this.api
          .jsonData(file.fileId, sheet?.sheetId)
          .pipe(
            takeUntil(this.cancelJson),
            takeUntil(this.boundary.resets),
            takeUntilDestroyed(this.destroy),
          ),
      );
      if (!this.currentJson(generation)) return;
      const formatted = formatStoredJson(raw);
      this.jsonText.set(formatted.text);
      this.jsonEmpty.set(formatted.empty);
    } catch (error) {
      if (!this.currentJson(generation)) return;
      const message = await this.jsonErrorMessage(error);
      if (this.currentJson(generation)) this.jsonError.set(message);
    } finally {
      if (this.currentJson(generation)) this.jsonLoading.set(false);
    }
  }

  closeJson(event?: Event): void {
    event?.preventDefault();
    event?.stopPropagation();
    ++this.jsonGeneration;
    this.jsonRequestKey = '';
    this.cancelJson.next();
    this.jsonOpen.set(false);
    this.jsonLoading.set(false);
    this.jsonText.set('');
    this.jsonError.set(null);
    this.jsonEmpty.set(false);
    const dialog = this.jsonDialog()?.nativeElement;
    if (dialog?.open) dialog.close();
    this.releaseJsonScroll?.();
    this.releaseJsonScroll = null;
    if (!this.finished && this.jsonReturnFocus?.isConnected)
      this.jsonReturnFocus.focus({ preventScroll: true });
    this.jsonReturnFocus = null;
    for (const { element, top, left } of this.jsonScroll) {
      if (!element.isConnected) continue;
      element.scrollTop = top;
      element.scrollLeft = left;
    }
    this.jsonScroll = [];
  }

  viewerDialogClosed(event: Event): void {
    if (event.target === event.currentTarget) this.close();
  }

  jsonDialogClosed(event: Event): void {
    event.stopPropagation();
    if (!this.jsonDialog()?.nativeElement.open && this.jsonOpen()) this.closeJson();
  }

  private currentJson(generation: number): boolean {
    return (
      !this.finished &&
      this.jsonOpen() &&
      generation === this.jsonGeneration &&
      this.jsonRequestKey === this.jsonTargetKey()
    );
  }

  private jsonTargetKey(): string {
    return `${this.file().fileId}:${this.jsonScope() === 'file' ? 'file' : this.activeSheetId()}`;
  }

  private jsonErrorMessage(error: unknown): Promise<string> {
    if (!(error instanceof HttpErrorResponse) || typeof error.error !== 'string')
      return apiErrorMessage(error);
    let body: unknown = null;
    try {
      body = JSON.parse(error.error) as unknown;
    } catch {
      // A text response can be an upstream HTML page; use the shared safe status message.
    }
    return apiErrorMessage(
      new HttpErrorResponse({
        error: body,
        headers: error.headers,
        status: error.status,
        statusText: error.statusText,
        url: error.url || undefined,
      }),
    );
  }

  close(): void {
    if (this.finished) return;
    this.finished = true;
    this.cleanup();
    this.dialog()?.nativeElement.close();
    this.closed.emit();
  }

  ngOnDestroy(): void {
    this.finished = true;
    this.cleanup();
    this.cancelMetadata.complete();
    this.cancelRows.complete();
    this.cancelJson.complete();
    this.dialog()?.nativeElement.close();
  }
  private cleanup(): void {
    this.closeReading(false);
    this.closeJson();
    ++this.generation;
    ++this.rowGeneration;
    this.cancelMetadata.next();
    this.cancelRows.next();
    this.details.set(null);
    this.rows.set(null);
    this.activeSheetId.set(null);
    this.releaseScroll?.();
    this.releaseScroll = null;
  }
}
