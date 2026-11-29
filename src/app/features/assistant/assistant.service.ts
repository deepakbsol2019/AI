import { computed, DestroyRef, effect, inject, Injectable, signal, untracked } from '@angular/core';
import { NavigationEnd, Router } from '@angular/router';
import { HttpErrorResponse } from '@angular/common/http';
import { firstValueFrom, Observable, takeUntil, timer } from 'rxjs';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { AuthSessionService } from '../user/services/auth-session.service';
import { AuthBoundaryService } from '../user/services/auth-boundary.service';
import { apiErrorMessage } from '../../shared/utils/api-error';
import {
  AssistantApiService,
  AssistantCapabilities,
  AssistantPageContext,
  AssistantRun,
  AssistantStep,
} from './assistant-api.service';
import { AssistantWorkspaceService } from './assistant-workspace.service';

interface PendingRequest {
  requestKey: string;
  message: string;
  uiContext: AssistantPageContext;
}
interface PendingAck {
  runId: number;
  step: AssistantStep;
  status: 'SUCCEEDED' | 'FAILED';
}

/** Route-independent coordination. All display/output state is memory-only and identity-scoped. */
@Injectable({ providedIn: 'root' })
export class AssistantService {
  private readonly api = inject(AssistantApiService);
  private readonly workspace = inject(AssistantWorkspaceService);
  private readonly session = inject(AuthSessionService);
  private readonly boundary = inject(AuthBoundaryService);
  private readonly router = inject(Router);
  private readonly destroy = inject(DestroyRef);
  private identity: string | null = null;
  private generation = 0;
  private capabilityWork: Promise<void> | null = null;
  private pendingRequest: PendingRequest | null = null;
  private pendingAck: PendingAck | null = null;
  private readonly claimed = new Set<string>();
  private readonly route = signal(this.router.url);
  private displayedScope = '';
  private readonly pages = new Map<
    string,
    {
      draft: string;
      messages: { kind: 'user' | 'assistant'; text: string }[];
      run: AssistantRun | null;
      error: string;
    }
  >();
  readonly capabilities = signal<AssistantCapabilities | null>(null);
  readonly opened = signal(false);
  readonly minimized = signal(false);
  readonly draft = signal('');
  readonly busy = signal(false);
  readonly error = signal('');
  readonly run = signal<AssistantRun | null>(null);
  readonly messages = signal<{ kind: 'user' | 'assistant'; text: string }[]>([]);
  readonly pageContext = computed<AssistantPageContext>(() => {
    const page = this.route().split(/[?#]/)[0] || '/';
    const local = this.workspace.pageContext?.();
    const known = local?.page === page ? local : this.describePage(page);
    const selectedBookId = this.workspace.selectedBookId();
    return { ...known, page, ...(selectedBookId ? { selectedBookId } : {}) };
  });
  readonly activity = computed(() => this.workspace.activity?.() || '');
  readonly welcome = computed(() => {
    const context = this.pageContext();
    return context.activeTab === 'CSV / Excel'
      ? 'You are on CSV / Excel. Ask to find or view a PDF book from your library.'
      : `You are on ${context.pageTitle}. Ask to find a book, view its PDF, or show its topics.`;
  });

  constructor() {
    this.boundary.resets.pipe(takeUntilDestroyed()).subscribe(() => this.reset());
    effect(() => {
      const user = this.session.user();
      const identity = user ? `${user.tenantId}:${user.userId}` : null;
      if (identity !== this.identity)
        untracked(() => {
          this.reset();
          this.identity = identity;
          if (identity) void this.refreshCapabilities(true);
        });
    });
    this.router.events.pipe(takeUntilDestroyed()).subscribe((event) => {
      if (event instanceof NavigationEnd) {
        this.route.set(event.urlAfterRedirects);
        if (this.session.user()) void this.refreshCapabilities(true);
      }
    });
    effect(() => {
      const context = this.pageContext();
      untracked(() => this.changeScope(context));
    });
  }
  async refreshCapabilities(background = false): Promise<void> {
    if (!this.session.user()) return;
    if (this.capabilityWork) return this.capabilityWork;
    const generation = this.generation;
    const work = this.request(this.api.capabilities(background))
      .then((value) => {
        if (this.active(generation)) {
          this.capabilities.set(value);
          if (!value.available) this.opened.set(false);
        }
      })
      .catch(async (failure) => {
        if (
          this.active(generation) &&
          failure instanceof HttpErrorResponse &&
          failure.status === 403
        ) {
          this.capabilities.set(null);
          this.opened.set(false);
        }
        if (this.active(generation) && !background) this.error.set(await apiErrorMessage(failure));
      })
      .finally(() => {
        if (this.capabilityWork === work) this.capabilityWork = null;
      });
    this.capabilityWork = work;
    return work;
  }
  async open(): Promise<void> {
    if (!this.capabilities()?.available) return;
    this.changeScope(this.pageContext());
    this.opened.set(true);
    this.minimized.set(false);
    await this.refreshCapabilities();
  }
  close(): void {
    this.opened.set(false);
  }
  minimize(): void {
    this.minimized.set(true);
  }
  restore(): void {
    this.opened.set(true);
    this.minimized.set(false);
  }
  canSend(): boolean {
    const status = this.run()?.status;
    return (
      !!this.capabilities()?.available &&
      !this.busy() &&
      !this.pendingRequest &&
      !!this.draft().trim() &&
      (!status || ['WAITING_USER', 'SUCCEEDED', 'FAILED', 'CANCELLED'].includes(status))
    );
  }
  async submit(): Promise<void> {
    if (!this.canSend()) return;
    const message = this.draft().trim();
    this.draft.set('');
    this.changeScope(this.pageContext());
    this.draft.set('');
    this.addMessage('user', message);
    const current = this.run();
    if (current?.status === 'WAITING_USER') {
      await this.continue({ message });
      return;
    }
    this.pendingRequest = {
      requestKey: crypto.randomUUID(),
      message,
      uiContext: {
        ...this.pageContext(),
      },
    };
    await this.retry();
  }
  async choose(bookId: number): Promise<void> {
    if (
      this.busy() ||
      this.run()?.status !== 'WAITING_USER' ||
      !this.run()?.choices?.some((book) => book.bookId === bookId)
    )
      return;
    await this.continue({ bookId });
  }
  private async continue(input: { message?: string; bookId?: number }): Promise<void> {
    const current = this.run();
    if (!current || this.busy()) return;
    await this.work(async (generation) => {
      await this.drive(
        await this.request(this.api.continue(current.id, input)),
        generation,
        current.id,
      );
    });
  }
  /** Retry a lost request with the same UUID, or resend only a pending completion acknowledgment. */
  async retry(): Promise<void> {
    if (this.busy() || !this.capabilities()?.available) return;
    await this.work(async (generation) => {
      if (this.pendingRequest) {
        const input = this.pendingRequest;
        const response = await this.request(this.api.start(input));
        if (!this.active(generation)) return;
        if (response.requestKey !== input.requestKey)
          throw new Error('The assistant returned a different request.');
        this.pendingRequest = null;
        await this.drive(response, generation);
      } else if (this.pendingAck) {
        const ack = this.pendingAck;
        const response = await this.request(this.api.acknowledge(ack.runId, ack.step, ack.status));
        if (!this.active(generation)) return;
        this.pendingAck = null;
        await this.drive(response, generation, ack.runId);
      } else if (this.run()) {
        const id = this.run()!.id;
        await this.drive(await this.request(this.api.run(id)), generation, id);
      }
    });
  }
  async cancelRun(): Promise<void> {
    const current = this.run();
    if (!current || this.busy()) return;
    await this.work(async (generation) => {
      const result = await this.request(this.api.cancel(current.id));
      if (this.active(generation)) {
        this.pendingAck = null;
        this.pendingRequest = null;
        this.accept(result, current.id);
      }
    });
  }
  private async work(operation: (generation: number) => Promise<void>): Promise<void> {
    const generation = this.generation;
    this.busy.set(true);
    this.error.set('');
    try {
      await operation(generation);
    } catch (failure) {
      if (this.active(generation)) {
        this.error.set(await apiErrorMessage(failure));
        if (failure instanceof HttpErrorResponse && failure.status === 403)
          await this.refreshCapabilities(true);
      }
    } finally {
      if (this.active(generation)) this.busy.set(false);
    }
  }
  private async drive(
    response: AssistantRun,
    generation: number,
    expectedRun?: number,
  ): Promise<void> {
    const pollingStarted = Date.now();
    while (this.active(generation)) {
      this.accept(response, expectedRun);
      expectedRun = response.id;
      const step = response.steps.find(
        (item) => item.executor === 'FRONTEND' && item.status === 'DISPATCHED',
      );
      if (!step) {
        if (response.processing && ['PENDING', 'RUNNING'].includes(response.status)) {
          if (Date.now() - pollingStarted > 10 * 60 * 1000)
            throw new Error(
              'This request is still processing. Refresh its status to continue watching.',
            );
          await this.request(timer(450));
          if (!this.active(generation)) return;
          response = await this.request(this.api.run(response.id));
          continue;
        }
        if (
          response.status === 'RUNNING' &&
          response.steps.some((item) => item.status === 'RUNNING')
        )
          this.error.set(
            'This run already has a claimed action. It will not be executed again. Refresh its status or cancel the run if its outcome is unknown.',
          );
        return;
      }
      const permitted = this.capabilities()?.actions.some(
        (action) =>
          action.actionKey === step.actionKey &&
          action.version === step.actionVersion &&
          action.executor === 'FRONTEND',
      );
      if (!permitted) throw new Error('You no longer have access to this assistant action.');
      const key = `${response.id}:${step.id}`;
      if (this.claimed.has(key))
        throw new Error('This action was already dispatched. Its execution will not be repeated.');
      const claimed = await this.request(this.api.claim(response.id, step));
      if (!this.active(generation)) return;
      const actual = claimed.steps.find((item) => item.id === step.id);
      if (
        claimed.id !== response.id ||
        actual?.status !== 'RUNNING' ||
        actual.actionKey !== step.actionKey ||
        actual.actionVersion !== step.actionVersion ||
        actual.executor !== 'FRONTEND' ||
        JSON.stringify(actual.arguments) !== JSON.stringify(step.arguments)
      )
        throw new Error('The action claim did not match the requested operation.');
      this.claimed.add(key);
      this.accept(claimed, response.id);
      let status: 'SUCCEEDED' | 'FAILED' = 'SUCCEEDED';
      let executionError = '';
      try {
        await this.workspace.execute(actual, response.id);
      } catch (failure) {
        status = 'FAILED';
        executionError = await apiErrorMessage(failure);
      }
      if (!this.active(generation)) return;
      this.pendingAck = { runId: response.id, step: actual, status };
      response = await this.request(this.api.acknowledge(response.id, actual, status));
      if (!this.active(generation)) return;
      this.pendingAck = null;
      if (executionError) this.error.set(executionError);
    }
  }
  private accept(value: AssistantRun, expectedRun?: number): void {
    if (
      !Number.isSafeInteger(value.id) ||
      value.id <= 0 ||
      (expectedRun !== undefined && value.id !== expectedRun)
    )
      throw new Error('The assistant returned a different run.');
    this.run.set(value);
    const latest = this.messages().at(-1);
    if (
      value.message &&
      latest?.text !== value.message &&
      (!value.progress?.length ||
        ['WAITING_USER', 'SUCCEEDED', 'FAILED', 'CANCELLED'].includes(value.status))
    )
      this.addMessage('assistant', value.message);
  }
  private describePage(page: string): { page: string; pageTitle: string; activeTab?: string } {
    if (page === '/') return { page, pageTitle: 'Home', activeTab: 'PDF' };
    if (/^\/spreadsheets\/[^/]+\/view$/.test(page))
      return { page, pageTitle: 'Spreadsheet viewer', activeTab: 'CSV / Excel' };
    const titles: Record<string, string> = {
      '/user/uploads': 'My Uploads',
      '/user/profile': 'Your Information',
      '/user/assistant': 'Assistant settings',
      '/user/users': 'User Management',
      '/user/users/new': 'Create User',
      '/user/roles': 'Role Management',
    };
    return {
      page,
      pageTitle:
        titles[page] || (/^\/user\/users\//.test(page) ? 'User Details' : 'Application page'),
    };
  }
  /** Keep a page's idle conversation in memory; never detach a run while an action is executing. */
  private changeScope(context: AssistantPageContext): void {
    const key = `${context.page}:${context.activeTab || ''}`;
    if (!this.displayedScope) {
      this.displayedScope = key;
      return;
    }
    if (
      key === this.displayedScope ||
      this.busy() ||
      this.pendingRequest ||
      this.pendingAck ||
      ['PENDING', 'RUNNING'].includes(this.run()?.status || '')
    )
      return;
    this.pages.set(this.displayedScope, {
      draft: this.draft(),
      messages: this.messages(),
      run: this.run(),
      error: this.error(),
    });
    if (this.pages.size > 20) this.pages.delete(this.pages.keys().next().value!);
    const saved = this.pages.get(key);
    this.displayedScope = key;
    this.draft.set(saved?.draft || '');
    this.messages.set(saved?.messages || []);
    this.run.set(saved?.run || null);
    this.error.set(saved?.error || '');
  }
  private addMessage(kind: 'user' | 'assistant', text: string): void {
    this.messages.update((items) => [...items, { kind, text }].slice(-80));
  }
  private request<T>(source: Observable<T>): Promise<T> {
    return firstValueFrom(
      source.pipe(takeUntil(this.boundary.resets), takeUntilDestroyed(this.destroy)),
    );
  }
  private active(generation: number): boolean {
    return generation === this.generation && !this.destroy.destroyed;
  }
  private reset(): void {
    this.generation++;
    this.capabilityWork = null;
    this.pendingRequest = null;
    this.pendingAck = null;
    this.claimed.clear();
    this.pages.clear();
    this.displayedScope = '';
    this.capabilities.set(null);
    this.run.set(null);
    this.messages.set([]);
    this.error.set('');
    this.draft.set('');
    this.busy.set(false);
    this.opened.set(false);
    this.minimized.set(false);
    this.workspace.selectedBookId.set(null);
  }
}
