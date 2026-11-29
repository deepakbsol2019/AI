import { DOCUMENT, JsonPipe } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  HostListener,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { firstValueFrom, Observable, takeUntil } from 'rxjs';
import { ApplicationLayoutComponent } from '../../layout/application-layout/application-layout.component';
import { apiErrorMessage } from '../../shared/utils/api-error';
import { downloadFilename } from '../../shared/utils/download-filename';
import { AuthBoundaryService } from '../user/services/auth-boundary.service';
import { BackgroundAuthenticationPausedError } from '../user/security/background-auth.context';
import {
  AiHelpApiService,
  ChatArtifact,
  ChatMessage,
  ChatPage,
  ChatProcessingStatus,
  ChatSource,
  ChatToolAction,
  ChatToolConfirmation,
  ChatToolResult,
} from './ai-help-api.service';

interface PendingToolConfirmation extends ChatToolConfirmation {
  pageId: number;
  revision: number;
  message: string;
  clientMessageId: string;
}

interface Confirmation {
  kind: 'clean' | 'delete' | 'tool';
  pageId: number;
  name: string;
  revision: number;
  tool?: PendingToolConfirmation;
}

interface DisplayMessage extends ChatMessage {
  clientRequestId?: string;
  afterMessageOrder?: number;
  pending?: boolean;
  failed?: boolean;
}

@Component({
  selector: 'app-ai-help',
  standalone: true,
  imports: [FormsModule, JsonPipe, ApplicationLayoutComponent],
  templateUrl: './ai-help.component.html',
  styleUrl: './ai-help.component.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AiHelpComponent {
  private readonly api = inject(AiHelpApiService);
  private readonly destroyRef = inject(DestroyRef);
  private readonly boundary = inject(AuthBoundaryService);
  private readonly document = inject(DOCUMENT);
  private readonly dialog = viewChild<ElementRef<HTMLElement>>('confirmDialog');
  private readonly messageList = viewChild<ElementRef<HTMLElement>>('messageList');
  private generation = 0;
  private viewVersion = 0;
  private messageMutation = 0;
  private olderPage = 0;
  private returnFocus: HTMLElement | null = null;
  private readonly retries = new Map<
    number,
    { text: string; requestId: string; revision: number }
  >();
  private readonly activeSubmissions = new Map<number, { token: symbol; revision: number }>();
  private readonly localMessages = new Map<number, DisplayMessage[]>();
  private nextLocalMessageId = -1;
  private mutationVersion = 0;
  private pollTimer: ReturnType<typeof setTimeout> | null = null;
  private pollAttempts = 0;
  private readonly drafts = signal<Record<number, string>>({});
  private readonly toolConfirmations = signal<Record<number, PendingToolConfirmation>>({});
  readonly pages = signal<ChatPage[]>([]);
  readonly selectedId = signal<number | null>(null);
  readonly selected = computed(
    () => this.pages().find((page) => page.pageId === this.selectedId()) ?? null,
  );
  readonly draft = computed(() => this.drafts()[this.selectedId() ?? -1] ?? '');
  readonly messages = signal<DisplayMessage[]>([]);
  readonly totalMessages = signal(0);
  readonly hasOlder = signal(false);
  readonly loading = signal(true);
  readonly loadingOlder = signal(false);
  readonly selecting = signal(false);
  readonly mutating = signal(false);
  readonly sending = signal<ReadonlySet<number>>(new Set());
  readonly exporting = signal<ReadonlySet<number>>(new Set());
  readonly error = signal('');
  readonly notice = signal('');
  readonly sources = signal<ChatSource[]>([]);
  readonly toolResults = signal<ChatToolResult[]>([]);
  readonly artifacts = signal<ChatArtifact[]>([]);
  readonly artifactError = signal('');
  readonly downloadingArtifacts = signal<ReadonlySet<string>>(new Set());
  readonly processing = signal<ChatProcessingStatus | null>(null);
  readonly checkingProcessing = signal(false);
  readonly serverBusy = computed(() => {
    const current = this.processing(),
      page = this.selected();
    return (
      current?.pageId === page?.pageId &&
      current?.revision === page?.revision &&
      !!current?.processing
    );
  });
  readonly waiting = computed(
    () => this.serverBusy() || this.sending().has(this.selectedId() ?? -1),
  );
  readonly pendingTool = computed(() => {
    const page = this.selected();
    const action = page ? this.toolConfirmations()[page.pageId] : null;
    return action?.revision === page?.revision ? action : null;
  });
  readonly confirmation = signal<Confirmation | null>(null);
  readonly confirmationText = signal('');
  readonly confirmationMatches = computed(() => {
    const phrase = this.confirmation()?.tool?.requiredPhrase;
    return !phrase || this.confirmationText() === phrase;
  });
  readonly renaming = signal(false);
  readonly editingPageId = signal<number | null>(null);
  readonly renameError = signal('');
  renameText = '';

  constructor() {
    this.boundary.resets.pipe(takeUntilDestroyed()).subscribe(() => this.reset());
    this.destroyRef.onDestroy(() => this.stopPolling());
    effect(() => {
      const dialog = this.dialog()?.nativeElement;
      if (this.confirmation() && dialog) dialog.querySelector<HTMLButtonElement>('button')?.focus();
    });
    void this.load();
  }

  async load(): Promise<void> {
    const generation = this.generation;
    this.viewVersion++;
    this.stopPolling();
    this.processing.set(null);
    this.checkingProcessing.set(false);
    this.pages.set([]);
    this.selectedId.set(null);
    this.messages.set([]);
    this.renaming.set(false);
    this.editingPageId.set(null);
    this.renameError.set('');
    this.toolConfirmations.set({});
    this.sources.set([]);
    this.toolResults.set([]);
    this.artifacts.set([]);
    this.artifactError.set('');
    this.loading.set(true);
    this.error.set('');
    try {
      const listing = await this.request(this.api.list());
      if (!this.active(generation)) return;
      this.pages.set(listing.pages);
      const page =
        listing.pages.find((item) => item.pageId === listing.lastSelectedPageId) ??
        listing.pages[0];
      if (!page) await this.create();
      else await this.selectPage(page, page.pageId !== listing.lastSelectedPageId);
    } catch (failure) {
      await this.showError(failure, generation);
    } finally {
      if (this.active(generation)) this.loading.set(false);
    }
  }

  async create(): Promise<void> {
    if (this.mutating() || this.selecting() || this.confirmation()) return;
    const generation = this.generation;
    this.mutating.set(true);
    this.error.set('');
    try {
      const page = await this.request(this.api.create());
      if (!this.active(generation)) return;
      this.pages.update((pages) => [...pages, page]);
      await this.selectPage(page, false);
    } catch (failure) {
      await this.showError(failure, generation);
    } finally {
      if (this.active(generation)) this.mutating.set(false);
    }
  }

  async selectPage(page: ChatPage, persist = true): Promise<void> {
    if (this.selecting() || this.confirmation() || (persist && this.mutating())) return;
    const previousRevision =
      this.activeSubmissions.get(page.pageId)?.revision ??
      this.pages().find((item) => item.pageId === page.pageId)?.revision ??
      page.revision;
    const generation = this.generation,
      view = ++this.viewVersion;
    this.stopPolling();
    this.processing.set(null);
    this.checkingProcessing.set(false);
    this.pollAttempts = 0;
    this.selecting.set(true);
    this.loading.set(true);
    this.error.set('');
    this.notice.set('');
    this.sources.set([]);
    this.toolResults.set([]);
    this.artifacts.set([]);
    this.artifactError.set('');
    this.messages.set([]);
    this.totalMessages.set(0);
    this.hasOlder.set(false);
    this.loadingOlder.set(false);
    this.selectedId.set(page.pageId);
    this.olderPage = 0;
    try {
      if (persist) {
        page = await this.request(this.api.select(page.pageId));
        if (!this.current(generation, view, page.pageId)) return;
        this.replacePage(page);
      }
      const mutation = this.messageMutation;
      const response = await this.request(this.api.messages(page.pageId));
      if (!this.current(generation, view, page.pageId)) return;
      if (response.revision < (this.selected()?.revision ?? 0)) return;
      if (response.revision !== previousRevision) this.fenceSubmission(page.pageId);
      this.pages.update((pages) =>
        pages.map((item) =>
          item.pageId === page.pageId ? { ...item, revision: response.revision } : item,
        ),
      );
      this.messages.set(
        this.withLocalMessages(
          page.pageId,
          mutation === this.messageMutation
            ? response.messages
            : this.merge(response.messages, this.messages()),
        ),
      );
      this.totalMessages.set(Math.max(response.totalElements, this.messages().length));
      this.hasOlder.set(response.hasOlder);
      await this.checkProcessing();
    } catch (failure) {
      if (this.current(generation, view, page.pageId))
        await this.showError(failure, generation, page.pageId);
    } finally {
      if (this.current(generation, view, page.pageId)) {
        this.loading.set(false);
        this.selecting.set(false);
      }
    }
  }

  async loadOlder(): Promise<void> {
    const page = this.selected();
    if (!page || this.loading() || this.loadingOlder() || !this.hasOlder() || this.confirmation())
      return;
    const generation = this.generation,
      view = this.viewVersion;
    this.loadingOlder.set(true);
    this.error.set('');
    try {
      const response = await this.request(this.api.messages(page.pageId, this.olderPage + 1));
      if (!this.current(generation, view, page.pageId)) return;
      if (response.revision !== this.selected()?.revision) {
        this.loadingOlder.set(false);
        await this.selectPage(this.selected()!, false);
        return;
      }
      this.olderPage++;
      this.messages.set(
        this.withLocalMessages(page.pageId, this.merge(response.messages, this.messages())),
      );
      this.totalMessages.set(Math.max(response.totalElements, this.messages().length));
      this.hasOlder.set(response.hasOlder);
    } catch (failure) {
      if (this.current(generation, view, page.pageId))
        await this.showError(failure, generation, page.pageId);
    } finally {
      if (this.current(generation, view, page.pageId)) this.loadingOlder.set(false);
    }
  }

  async checkProcessing(automatic = false): Promise<void> {
    const page = this.selected();
    if (!page || this.checkingProcessing()) return;
    const generation = this.generation,
      view = this.viewVersion;
    if (!automatic) this.pollAttempts = 0;
    const wasProcessing = this.serverBusy();
    let paused = false;
    this.checkingProcessing.set(true);
    try {
      const status = await this.request(this.api.processing(page.pageId, automatic));
      if (!this.current(generation, view, page.pageId)) return;
      if (status.pageId !== page.pageId)
        throw new Error('The processing status did not match this chat.');
      if (status.revision < (this.selected()?.revision ?? 0)) return;
      const changed = status.revision !== this.selected()?.revision;
      this.processing.set(status);
      if (changed) {
        this.replacePage({ ...this.selected()!, revision: status.revision });
        this.fenceSubmission(page.pageId);
      }
      if (changed || (wasProcessing && !status.processing)) {
        await this.refreshMessages(page.pageId, generation, view, changed, automatic);
        if (this.current(generation, view, page.pageId) && !status.processing)
          this.notice.set(
            'The previous request has finished. Review its saved reply before repeating an action.',
          );
      }
    } catch (failure) {
      paused = failure instanceof BackgroundAuthenticationPausedError;
      if (this.current(generation, view, page.pageId))
        await this.showError(failure, generation, page.pageId);
    } finally {
      if (this.current(generation, view, page.pageId)) {
        this.checkingProcessing.set(false);
        if (this.waiting() && !paused) this.schedulePoll();
        else this.stopPolling();
      }
    }
  }

  private schedulePoll(): void {
    if (this.pollTimer !== null || this.pollAttempts >= 20 || !this.waiting()) return;
    const generation = this.generation,
      view = this.viewVersion,
      id = this.selectedId();
    this.pollTimer = setTimeout(() => {
      this.pollTimer = null;
      if (id === null || !this.current(generation, view, id)) return;
      this.pollAttempts++;
      void this.checkProcessing(true);
    }, 3000);
  }

  private stopPolling(): void {
    if (this.pollTimer !== null) clearTimeout(this.pollTimer);
    this.pollTimer = null;
  }

  private async refreshMessages(
    pageId: number,
    generation: number,
    view: number,
    replace: boolean,
    background = false,
  ): Promise<void> {
    const response = await this.request(this.api.messages(pageId, 0, background));
    if (
      !this.current(generation, view, pageId) ||
      response.revision < (this.selected()?.revision ?? 0)
    )
      return;
    if (response.revision !== this.selected()?.revision) {
      this.fenceSubmission(pageId);
      this.processing.set(null);
      replace = true;
    }
    this.replacePage({ ...this.selected()!, revision: response.revision });
    this.messageMutation++;
    this.messages.set(
      this.withLocalMessages(
        pageId,
        replace ? response.messages : this.merge(this.messages(), response.messages),
      ),
    );
    this.totalMessages.set(Math.max(response.totalElements, this.messages().length));
    this.hasOlder.set(response.hasOlder);
    this.olderPage = 0;
  }

  setDraft(text: string): void {
    const id = this.selectedId();
    if (id === null) return;
    this.drafts.update((drafts) => ({ ...drafts, [id]: text }));
  }
  composerKey(event: KeyboardEvent): void {
    if (event.isComposing) return;
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      void this.send();
    }
  }
  async send(): Promise<void> {
    const page = this.selected(),
      text = this.draft();
    if (
      !page ||
      !text.trim() ||
      this.loading() ||
      this.sending().has(page.pageId) ||
      this.mutating() ||
      this.confirmation()
    )
      return;
    const retry = this.retries.get(page.pageId);
    const requestId =
      retry?.text === text && retry.revision === page.revision
        ? retry.requestId
        : crypto.randomUUID();
    this.retries.set(page.pageId, { text, requestId, revision: page.revision });
    this.clearToolConfirmation(page.pageId);
    this.drafts.update((drafts) => ({ ...drafts, [page.pageId]: '' }));
    await this.submit(page, text, requestId);
  }

  private async submit(
    page: ChatPage,
    text: string,
    requestId: string,
    action?: ChatToolAction,
  ): Promise<boolean> {
    const generation = this.generation;
    const submission = Symbol();
    this.activeSubmissions.set(page.pageId, { token: submission, revision: page.revision });
    this.sending.update((ids) => new Set([...ids, page.pageId]));
    this.addOptimisticMessage(page.pageId, text, requestId);
    this.scrollToLatest(page.pageId);
    this.error.set('');
    this.notice.set('');
    this.schedulePoll();
    try {
      const response = await this.request(
        this.api.send(page.pageId, page.revision, text, requestId, action),
      );
      if (
        !this.active(generation) ||
        this.activeSubmissions.get(page.pageId)?.token !== submission ||
        this.pages().find((item) => item.pageId === page.pageId)?.revision !== page.revision
      )
        return false;
      if (
        response.pageId !== page.pageId ||
        response.message.pageId !== page.pageId ||
        (response.assistantMessage && response.assistantMessage.pageId !== page.pageId)
      )
        throw new Error('The response did not match the selected chat. Reload this conversation.');
      if (response.revision !== page.revision) {
        await this.checkProcessing();
        return false;
      }
      this.retries.delete(page.pageId);
      this.clearToolConfirmation(page.pageId);
      const currentPage = this.pages().find((item) => item.pageId === page.pageId);
      if (
        response.assistantStatus === 'CONFIRMATION_REQUIRED' &&
        response.confirmation &&
        currentPage?.revision === response.revision
      ) {
        const confirmation = response.confirmation;
        this.toolConfirmations.update((pending) => ({
          ...pending,
          [page.pageId]: {
            ...confirmation,
            pageId: page.pageId,
            revision: response.revision,
            message: text,
            clientMessageId: crypto.randomUUID(),
          },
        }));
      }
      this.messageMutation++;
      this.removeOptimisticMessage(page.pageId, requestId);
      if (this.selectedId() === page.pageId && response.revision === this.selected()?.revision) {
        const incoming = [
          response.message,
          ...(response.assistantMessage ? [response.assistantMessage] : []),
        ];
        const existing = new Set(
          this.messages()
            .filter((message) => message.messageId > 0)
            .map((message) => message.messageId),
        );
        this.messages.set(
          this.withLocalMessages(
            page.pageId,
            this.merge(
              this.messages().filter((message) => message.clientRequestId !== requestId),
              incoming,
            ),
          ),
        );
        this.totalMessages.update(
          (total) => total + incoming.filter((message) => !existing.has(message.messageId)).length,
        );
        this.sources.set(response.sources ?? []);
        this.toolResults.set(response.tools ?? []);
        this.artifacts.set(response.artifacts ?? []);
        this.artifactError.set('');
        if (response.assistantStatus === 'FAILED')
          this.error.set(response.acknowledgment || 'The request could not be completed.');
        else this.notice.set(response.acknowledgment);
        this.processing.set(null);
        this.stopPolling();
        this.scrollToLatest(page.pageId);
      }
      return true;
    } catch (failure) {
      this.finishOptimisticMessage(page.pageId, requestId, true);
      if (
        this.activeSubmissions.get(page.pageId)?.token === submission &&
        this.selectedId() === page.pageId
      ) {
        await this.showError(failure, generation, page.pageId);
        if (failure instanceof HttpErrorResponse && failure.status === 409) {
          void this.checkProcessing();
        }
      }
      return false;
    } finally {
      if (
        this.active(generation) &&
        this.activeSubmissions.get(page.pageId)?.token === submission
      ) {
        this.finishOptimisticMessage(page.pageId, requestId, false);
        this.activeSubmissions.delete(page.pageId);
        this.sending.update((ids) => {
          const next = new Set(ids);
          next.delete(page.pageId);
          return next;
        });
        if (!this.serverBusy()) this.stopPolling();
      }
    }
  }

  askTool(trigger?: Event): void {
    const tool = this.pendingTool(),
      page = this.selected();
    if (
      !tool ||
      !page ||
      this.loading() ||
      this.mutating() ||
      this.confirmation() ||
      this.sending().has(page.pageId)
    )
      return;
    this.returnFocus = trigger?.currentTarget instanceof HTMLElement ? trigger.currentTarget : null;
    this.error.set('');
    this.confirmationText.set('');
    this.confirmation.set({
      kind: 'tool',
      pageId: page.pageId,
      name: page.name,
      revision: page.revision,
      tool,
    });
  }

  dismissTool(): void {
    const page = this.selected();
    if (page && !this.confirmation() && !this.sending().has(page.pageId)) {
      this.clearToolConfirmation(page.pageId);
      this.notice.set('Action cancelled.');
    }
  }

  beginRename(page = this.selected()): void {
    if (!page || this.mutating() || this.confirmation()) return;
    this.renameText = page.name;
    this.editingPageId.set(page.pageId);
    this.renaming.set(true);
    this.renameError.set('');
    queueMicrotask(() => {
      if (this.editingPageId() !== page.pageId || this.destroyRef.destroyed) return;
      const input = this.document.getElementById(
        `chat-page-name-${page.pageId}`,
      ) as HTMLInputElement | null;
      input?.focus();
      input?.select();
    });
  }
  async rename(): Promise<void> {
    const page = this.pages().find((item) => item.pageId === this.editingPageId()),
      name = this.renameText.trim();
    if (!page || this.mutating() || this.confirmation()) return;
    if (!name || name.length > 150) {
      this.renameError.set('Enter a name of 1 to 150 characters.');
      return;
    }
    const generation = this.generation;
    this.mutating.set(true);
    this.renameError.set('');
    try {
      const updated = await this.request(this.api.rename(page.pageId, name));
      if (!this.active(generation)) return;
      if (updated.pageId !== page.pageId)
        throw new Error('The renamed chat did not match the selected entry.');
      this.replacePage({
        ...updated,
        revision: Math.max(
          updated.revision,
          this.pages().find((item) => item.pageId === page.pageId)?.revision ?? 0,
        ),
      });
      this.renaming.set(false);
      this.editingPageId.set(null);
    } catch (failure) {
      const message = await apiErrorMessage(failure);
      if (this.active(generation) && this.editingPageId() === page.pageId)
        this.renameError.set(message);
    } finally {
      if (this.active(generation)) this.mutating.set(false);
    }
  }

  ask(kind: 'clean' | 'delete', trigger?: Event): void {
    const page = this.selected();
    if (
      !page ||
      this.loading() ||
      this.loadingOlder() ||
      this.mutating() ||
      this.sending().has(page.pageId) ||
      this.exporting().has(page.pageId)
    )
      return;
    this.returnFocus = trigger?.currentTarget instanceof HTMLElement ? trigger.currentTarget : null;
    this.error.set('');
    this.confirmationText.set('');
    this.confirmation.set({ kind, pageId: page.pageId, name: page.name, revision: page.revision });
  }
  cancel(): void {
    if (!this.mutating()) {
      const action = this.confirmation();
      if (action?.kind === 'tool') {
        this.clearToolConfirmation(action.pageId);
        this.notice.set('Action cancelled.');
      }
      this.confirmation.set(null);
      this.confirmationText.set('');
      this.error.set('');
      this.returnFocus?.focus();
    }
  }
  async confirm(): Promise<void> {
    const action = this.confirmation();
    if (
      !action ||
      this.mutating() ||
      this.exporting().has(action.pageId) ||
      (action.kind === 'tool' && !this.confirmationMatches())
    )
      return;
    const generation = this.generation;
    const mutation = ++this.mutationVersion;
    this.mutating.set(true);
    this.error.set('');
    try {
      if (action.kind === 'tool') {
        const tool = action.tool,
          page = this.selected();
        if (!tool || !page || page.pageId !== tool.pageId || page.revision !== tool.revision)
          throw new Error('This action is no longer current. Send your request again.');
        const confirmationText = this.confirmationText();
        this.confirmation.set(null);
        this.confirmationText.set('');
        this.mutating.set(false);
        this.returnFocus?.focus();
        const completed = await this.submit(page, tool.message, tool.clientMessageId, {
          tool: tool.tool,
          arguments: tool.arguments,
          confirmationToken: tool.token,
          ...(tool.requiredPhrase ? { confirmationText } : {}),
        });
        if (completed && this.active(generation) && mutation === this.mutationVersion) {
          this.confirmation.set(null);
          this.confirmationText.set('');
          this.returnFocus?.focus();
        }
      } else if (action.kind === 'clean') {
        const page = await this.request(this.api.clean(action.pageId, action.revision));
        if (!this.active(generation)) return;
        this.viewVersion++;
        this.stopPolling();
        this.processing.set(null);
        this.checkingProcessing.set(false);
        this.messageMutation++;
        this.replacePage(page);
        this.messages.set([]);
        this.totalMessages.set(0);
        this.hasOlder.set(false);
        this.olderPage = 0;
        this.retries.delete(action.pageId);
        this.localMessages.delete(action.pageId);
        this.clearToolConfirmation(action.pageId);
        this.sources.set([]);
        this.toolResults.set([]);
        this.artifacts.set([]);
        this.artifactError.set('');
        this.notice.set('All stored messages in this chat were removed.');
        this.confirmation.set(null);
      } else {
        const result = await this.request(this.api.delete(action.pageId, action.revision));
        if (!this.active(generation)) return;
        this.viewVersion++;
        this.stopPolling();
        this.processing.set(null);
        this.checkingProcessing.set(false);
        this.pages.update((pages) => pages.filter((page) => page.pageId !== action.pageId));
        this.messages.set([]);
        this.selectedId.set(null);
        this.totalMessages.set(0);
        this.hasOlder.set(false);
        this.drafts.update((drafts) => {
          const next = { ...drafts };
          delete next[action.pageId];
          return next;
        });
        this.retries.delete(action.pageId);
        this.localMessages.delete(action.pageId);
        this.clearToolConfirmation(action.pageId);
        this.confirmation.set(null);
        const next =
          this.pages().find((page) => page.pageId === result.lastSelectedPageId) ?? this.pages()[0];
        if (next) await this.selectPage(next, false);
        else {
          this.mutating.set(false);
          await this.create();
        }
      }
    } catch (failure) {
      await this.showError(failure, generation);
    } finally {
      if (this.active(generation) && mutation === this.mutationVersion) this.mutating.set(false);
    }
  }

  async download(page = this.selected()): Promise<void> {
    if (!page || this.exporting().has(page.pageId) || this.mutating()) return;
    const generation = this.generation;
    this.exporting.update((ids) => new Set([...ids, page.pageId]));
    this.error.set('');
    try {
      const response = await this.request(this.api.pdf(page.pageId));
      if (!this.active(generation)) return;
      const blob = response.body;
      if (!blob || blob.size === 0) throw new Error('This chat has no conversation to download.');
      if (!blob.type.toLowerCase().includes('pdf'))
        throw new HttpErrorResponse({ error: blob, status: 502 });
      const filename = downloadFilename(
        response.headers.get('Content-Disposition'),
        `${page.name}.pdf`,
      );
      this.saveBlob(blob, filename);
      if (this.selectedId() === page.pageId) this.notice.set(`Download ready: ${filename}`);
    } catch (failure) {
      await this.showError(failure, generation);
    } finally {
      if (this.active(generation))
        this.exporting.update((ids) => {
          const next = new Set(ids);
          next.delete(page.pageId);
          return next;
        });
    }
  }

  async downloadArtifact(artifact: ChatArtifact): Promise<void> {
    if (this.downloadingArtifacts().has(artifact.url) || this.confirmation()) return;
    const generation = this.generation,
      pageId = this.selectedId();
    this.downloadingArtifacts.update((urls) => new Set([...urls, artifact.url]));
    this.artifactError.set('');
    try {
      const response = await this.request(this.api.artifact(artifact));
      if (!this.active(generation)) return;
      const blob = response.body;
      if (!blob || !blob.size) throw new Error('The requested download was empty.');
      const expected = artifact.mediaType?.split(';')[0].toLowerCase().trim();
      const actual = blob.type.split(';')[0].toLowerCase().trim();
      if (expected && actual && actual !== expected && actual !== 'application/octet-stream')
        throw new HttpErrorResponse({ error: blob, status: 502 });
      this.saveBlob(
        blob,
        downloadFilename(response.headers.get('Content-Disposition'), artifact.name),
      );
    } catch (failure) {
      const message = await apiErrorMessage(failure);
      if (
        this.active(generation) &&
        this.selectedId() === pageId &&
        this.artifacts().some((item) => item.url === artifact.url)
      )
        this.artifactError.set(message);
    } finally {
      if (this.active(generation))
        this.downloadingArtifacts.update((urls) => {
          const next = new Set(urls);
          next.delete(artifact.url);
          return next;
        });
    }
  }

  private saveBlob(blob: Blob, filename: string): void {
    const url = URL.createObjectURL(blob),
      link = this.document.createElement('a');
    link.href = url;
    link.download = filename;
    link.hidden = true;
    this.document.body.appendChild(link);
    try {
      link.click();
    } finally {
      link.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    }
  }

  @HostListener('document:keydown', ['$event'])
  keyboard(event: KeyboardEvent): void {
    if (!this.confirmation()) return;
    if (event.key === 'Escape') {
      event.preventDefault();
      this.cancel();
      return;
    }
    if (event.key !== 'Tab') return;
    const controls = [
      ...(this.dialog()?.nativeElement.querySelectorAll<HTMLElement>('*') ?? []),
    ].filter(
      (element) =>
        element.tagName === 'SUMMARY' ||
        (['BUTTON', 'INPUT'].includes(element.tagName) &&
          !(element as HTMLButtonElement | HTMLInputElement).disabled),
    );
    const first = controls[0],
      last = controls.at(-1);
    if (event.shiftKey && this.document.activeElement === first) {
      event.preventDefault();
      last?.focus();
    } else if (!event.shiftKey && this.document.activeElement === last) {
      event.preventDefault();
      first?.focus();
    }
  }
  private request<T>(request: Observable<T>): Promise<T> {
    return firstValueFrom(
      request.pipe(takeUntil(this.boundary.resets), takeUntilDestroyed(this.destroyRef)),
    );
  }
  private active(generation: number): boolean {
    return generation === this.generation && !this.destroyRef.destroyed;
  }
  private current(generation: number, view: number, id: number): boolean {
    return this.active(generation) && view === this.viewVersion && id === this.selectedId();
  }
  private replacePage(page: ChatPage): void {
    this.pages.update((pages) => pages.map((item) => (item.pageId === page.pageId ? page : item)));
  }
  private scrollToLatest(pageId: number): void {
    const generation = this.generation;
    this.document.defaultView?.requestAnimationFrame(() => {
      if (!this.active(generation) || this.selectedId() !== pageId) return;
      const list = this.messageList()?.nativeElement;
      if (list) list.scrollTop = list.scrollHeight;
    });
  }
  private addOptimisticMessage(pageId: number, text: string, requestId: string): void {
    const local = this.localMessages.get(pageId) ?? [];
    const existing = local.find((message) => message.clientRequestId === requestId);
    if (existing) {
      existing.pending = true;
      existing.failed = false;
    } else {
      const known = this.selectedId() === pageId ? this.messages() : local;
      local.push({
        messageId: this.nextLocalMessageId--,
        pageId,
        senderRole: 'USER',
        content: text,
        createdAt: new Date().toISOString(),
        messageOrder: Math.max(0, ...known.map((message) => message.messageOrder)) + 1,
        clientRequestId: requestId,
        afterMessageOrder: Math.max(
          0,
          ...known
            .filter((message) => message.messageId > 0)
            .map((message) => message.messageOrder),
        ),
        pending: true,
        failed: false,
      });
    }
    this.localMessages.set(pageId, local);
    if (this.selectedId() === pageId)
      this.messages.set(this.withLocalMessages(pageId, this.messages()));
  }
  private removeOptimisticMessage(pageId: number, requestId: string): void {
    this.localMessages.set(
      pageId,
      (this.localMessages.get(pageId) ?? []).filter(
        (message) => message.clientRequestId !== requestId,
      ),
    );
  }
  private finishOptimisticMessage(pageId: number, requestId: string, failed: boolean): void {
    const local = this.localMessages.get(pageId) ?? [];
    const message = local.find((item) => item.clientRequestId === requestId);
    if (!message) return;
    message.pending = false;
    message.failed = message.failed || failed;
    if (this.selectedId() === pageId)
      this.messages.set(this.withLocalMessages(pageId, this.messages()));
  }
  private withLocalMessages(pageId: number, records: ChatMessage[]): DisplayMessage[] {
    const saved: DisplayMessage[] = [
      ...new Map(
        records
          .filter((message) => message.messageId > 0)
          .map((message) => {
            const {
              clientRequestId: _request,
              afterMessageOrder: _after,
              pending: _pending,
              failed: _failed,
              ...record
            } = message as DisplayMessage;
            return [record.messageId, record] as const;
          }),
      ).values(),
    ];
    const local = this.localMessages.get(pageId) ?? [];
    const retained: DisplayMessage[] = [];
    const claimed = new Set<number>();
    for (const message of local) {
      let index = saved.findIndex(
        (record) =>
          !claimed.has(record.messageId) &&
          record.senderRole === 'USER' &&
          record.content === message.content &&
          record.messageOrder === message.messageOrder,
      );
      // A prior reply may have been persisted after this request predicted its position.
      // Restrict fallback to the active submission and records newer than its saved history.
      if (index < 0 && message.pending) {
        index = saved.findIndex(
          (record) =>
            record.messageId > 0 &&
            !claimed.has(record.messageId) &&
            record.senderRole === 'USER' &&
            record.content === message.content &&
            record.messageOrder > (message.afterMessageOrder ?? 0),
        );
      }
      if (index >= 0) {
        const record = saved[index];
        claimed.add(record.messageId);
        message.messageOrder = record.messageOrder;
        const next = saved
          .filter((item) => item.messageOrder > record.messageOrder)
          .sort((a, b) => a.messageOrder - b.messageOrder)[0];
        if (!message.pending && next?.senderRole === 'ASSISTANT') continue;
        saved[index] = {
          ...record,
          clientRequestId: message.clientRequestId,
          pending: message.pending,
          failed: message.failed,
        };
      } else saved.push({ ...message });
      retained.push(message);
    }
    this.localMessages.set(pageId, retained);
    return saved.sort(
      (a, b) =>
        a.messageOrder - b.messageOrder ||
        (a.messageId < 0 && b.messageId > 0
          ? -1
          : b.messageId < 0 && a.messageId > 0
            ? 1
            : b.messageId - a.messageId),
    );
  }
  private merge(first: ChatMessage[], second: ChatMessage[]): ChatMessage[] {
    return [
      ...new Map([...first, ...second].map((message) => [message.messageId, message])).values(),
    ].sort((a, b) => a.messageOrder - b.messageOrder || a.messageId - b.messageId);
  }
  private clearToolConfirmation(pageId: number): void {
    this.toolConfirmations.update((pending) => {
      const next = { ...pending };
      delete next[pageId];
      return next;
    });
  }
  private fenceSubmission(pageId: number): void {
    this.localMessages.delete(pageId);
    this.activeSubmissions.delete(pageId);
    this.sending.update((ids) => {
      const next = new Set(ids);
      next.delete(pageId);
      return next;
    });
    this.retries.delete(pageId);
    this.clearToolConfirmation(pageId);
  }
  private async showError(failure: unknown, generation: number, pageId?: number): Promise<void> {
    const message = await apiErrorMessage(failure);
    if (this.active(generation) && (pageId === undefined || this.selectedId() === pageId))
      this.error.set(message);
  }
  private reset(): void {
    this.generation++;
    this.viewVersion++;
    this.stopPolling();
    this.processing.set(null);
    this.checkingProcessing.set(false);
    this.pollAttempts = 0;
    this.mutationVersion++;
    this.activeSubmissions.clear();
    this.messageMutation++;
    this.pages.set([]);
    this.selectedId.set(null);
    this.messages.set([]);
    this.totalMessages.set(0);
    this.drafts.set({});
    this.localMessages.clear();
    this.retries.clear();
    this.toolConfirmations.set({});
    this.sources.set([]);
    this.toolResults.set([]);
    this.artifacts.set([]);
    this.artifactError.set('');
    this.downloadingArtifacts.set(new Set());
    this.hasOlder.set(false);
    this.sending.set(new Set());
    this.exporting.set(new Set());
    this.confirmation.set(null);
    this.confirmationText.set('');
    this.error.set('');
    this.notice.set('');
    this.loading.set(false);
    this.loadingOlder.set(false);
    this.selecting.set(false);
    this.mutating.set(false);
    this.renaming.set(false);
    this.editingPageId.set(null);
    this.renameError.set('');
  }
}
