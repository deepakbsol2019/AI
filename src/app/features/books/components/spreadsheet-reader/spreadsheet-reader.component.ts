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
import { apiErrorMessage } from '../../../../shared/utils/api-error';
import { lockLibraryScroll } from '../../../../shared/utils/scroll-lock';
import { AuthBoundaryService } from '../../../user/services/auth-boundary.service';
import { SpreadsheetApiService } from '../../data-access/spreadsheet-api.service';
import { ReaderPageMode } from '../../models/reader-spreads';
import { SpreadsheetFile } from '../../models/spreadsheet.models';
import {
  buildSpreadsheetReader,
  nextSpreadsheetPosition,
  previousSpreadsheetPosition,
  SpreadsheetReadingDocument,
  spreadsheetVisiblePages,
} from '../../models/spreadsheet-reader';

/** A temporary reading presentation. The parent keeps its spreadsheet table mounted. */
@Component({
  selector: 'app-spreadsheet-reader',
  templateUrl: './spreadsheet-reader.component.html',
  styleUrl: './spreadsheet-reader.component.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SpreadsheetReaderComponent implements OnDestroy {
  readonly file = input.required<SpreadsheetFile>();
  readonly sheetId = input<number | null>(null);
  readonly exited = output<void>();
  private readonly api = inject(SpreadsheetApiService);
  private readonly boundary = inject(AuthBoundaryService);
  private readonly destroy = inject(DestroyRef);
  private readonly document = inject(DOCUMENT);
  private readonly dialog = viewChild<ElementRef<HTMLDialogElement>>('readerDialog');
  readonly readingDocument = signal<SpreadsheetReadingDocument | null>(null);
  readonly loading = signal(true);
  readonly error = signal('');
  readonly position = signal(0);
  readonly pageMode = signal<ReaderPageMode>(
    typeof window !== 'undefined' && window.innerWidth > 700 ? 'double' : 'single',
  );
  private readonly spreadAnchor = signal(1);
  readonly pageCount = computed(() => this.readingDocument()?.pages.length || 0);
  readonly displayedPages = computed(() =>
    spreadsheetVisiblePages(
      this.position(),
      this.pageCount(),
      this.pageMode(),
      this.spreadAnchor(),
    ),
  );
  readonly pages = computed(() => {
    const document = this.readingDocument();
    return document ? this.displayedPages().map((page) => document.pages[page - 1]) : [];
  });
  readonly canPrevious = computed(
    () =>
      !this.loading() &&
      !this.error() &&
      previousSpreadsheetPosition(
        this.position(),
        this.pageCount(),
        this.pageMode(),
        this.spreadAnchor(),
      ) !== null,
  );
  readonly canNext = computed(
    () =>
      !this.loading() &&
      !this.error() &&
      nextSpreadsheetPosition(
        this.position(),
        this.pageCount(),
        this.pageMode(),
        this.spreadAnchor(),
      ) !== null,
  );
  readonly pageLabel = computed(() => {
    if (this.loading()) return 'Loading…';
    if (this.error()) return 'Reader unavailable';
    if (this.position() === 0)
      return this.pageCount()
        ? `Cover · ${this.pageCount()} data pages`
        : 'Cover · No data records';
    const pages = this.displayedPages();
    return pages.length === 2
      ? `Pages ${pages[0]}–${pages[1]} of ${this.pageCount()}`
      : `Page ${pages[0]} of ${this.pageCount()}`;
  });
  private readonly cancel = new Subject<void>();
  private generation = 0;
  private finished = false;
  private releaseScroll: (() => void) | null = null;
  private returnFocus: HTMLElement | null = null;

  constructor() {
    effect(() => {
      const fileId = this.file().fileId;
      const sheetId = this.sheetId();
      untracked(() => void this.load(fileId, sheetId));
    });
    this.boundary.resets.pipe(takeUntilDestroyed()).subscribe(() => this.exit());
    afterNextRender(() => {
      if (this.finished) return;
      this.returnFocus =
        this.document.activeElement instanceof HTMLElement ? this.document.activeElement : null;
      this.releaseScroll = lockLibraryScroll(this.document);
      this.dialog()?.nativeElement.showModal();
    });
  }

  async load(fileId = this.file().fileId, sheetId = this.sheetId()): Promise<void> {
    if (this.finished) return;
    const generation = ++this.generation;
    this.cancel.next();
    this.readingDocument.set(null);
    this.position.set(0);
    this.spreadAnchor.set(1);
    this.loading.set(true);
    this.error.set('');
    try {
      const raw = await firstValueFrom(
        this.api
          .jsonData(fileId, sheetId ?? undefined)
          .pipe(
            takeUntil(this.cancel),
            takeUntil(this.boundary.resets),
            takeUntilDestroyed(this.destroy),
          ),
      );
      if (!this.current(generation)) return;
      let value: unknown;
      try {
        value = JSON.parse(raw) as unknown;
      } catch {
        throw new Error('The service did not return valid spreadsheet data. Please try again.');
      }
      const document = buildSpreadsheetReader(value, fileId, sheetId);
      if (this.current(generation)) this.readingDocument.set(document);
    } catch (failure) {
      if (!this.current(generation)) return;
      const message = await this.readableError(failure);
      if (this.current(generation)) this.error.set(message);
    } finally {
      if (this.current(generation)) this.loading.set(false);
    }
  }

  navigate(direction: -1 | 1): void {
    if (this.loading() || this.error() || this.finished) return;
    const target =
      direction === 1
        ? nextSpreadsheetPosition(
            this.position(),
            this.pageCount(),
            this.pageMode(),
            this.spreadAnchor(),
          )
        : previousSpreadsheetPosition(
            this.position(),
            this.pageCount(),
            this.pageMode(),
            this.spreadAnchor(),
          );
    if (target !== null) this.position.set(target);
  }

  setPageMode(mode: ReaderPageMode): void {
    if (this.loading() || this.error() || mode === this.pageMode()) return;
    if (mode === 'double') this.spreadAnchor.set(this.position() || 1);
    this.pageMode.set(mode);
  }

  exit(event?: Event): void {
    event?.preventDefault();
    event?.stopPropagation();
    if (this.finished) return;
    this.finish();
    this.exited.emit();
  }

  dialogClosed(event: Event): void {
    event.stopPropagation();
    if (!this.dialog()?.nativeElement.open) this.exit();
  }

  ngOnDestroy(): void {
    this.finish();
    this.cancel.complete();
  }

  private finish(): void {
    if (this.finished) return;
    this.finished = true;
    ++this.generation;
    this.cancel.next();
    const dialog = this.dialog()?.nativeElement;
    if (dialog?.open) dialog.close();
    this.releaseScroll?.();
    this.releaseScroll = null;
    if (this.returnFocus?.isConnected) this.returnFocus.focus({ preventScroll: true });
    this.returnFocus = null;
    this.readingDocument.set(null);
  }

  private current(generation: number): boolean {
    return !this.finished && generation === this.generation && !this.destroy.destroyed;
  }

  private readableError(failure: unknown): Promise<string> {
    if (!(failure instanceof HttpErrorResponse) || typeof failure.error !== 'string')
      return apiErrorMessage(failure);
    let body: unknown = null;
    try {
      body = JSON.parse(failure.error) as unknown;
    } catch {
      /* Use the shared status fallback. */
    }
    return apiErrorMessage(
      new HttpErrorResponse({
        error: body,
        headers: failure.headers,
        status: failure.status,
        statusText: failure.statusText,
        url: failure.url || undefined,
      }),
    );
  }
}
