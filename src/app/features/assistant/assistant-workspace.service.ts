import { inject, Injectable, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Router } from '@angular/router';
import { firstValueFrom, takeUntil } from 'rxjs';
import { AssistantApiService, AssistantStep } from './assistant-api.service';
import type { Book } from '../books/models/book.models';
import { AuthBoundaryService } from '../user/services/auth-boundary.service';

export type BookViewAction = 'OPEN_BOOK' | 'VIEW_PDF' | 'SHOW_TOPICS';
export type WorkspaceHandler = (action: BookViewAction, book: Book) => Promise<void>;
export interface WorkspacePage {
  page: string;
  pageTitle: string;
  activeTab?: string;
}

/** The routed page owns its views; the root assistant keeps coordination across navigation. */
@Injectable({ providedIn: 'root' })
export class AssistantWorkspaceService {
  private readonly router = inject(Router, { optional: true });
  private readonly api = inject(AssistantApiService);
  private readonly boundary = inject(AuthBoundaryService);
  private epoch = 0;
  private handler: WorkspaceHandler | null = null;
  private openHome: (() => void) | null = null;
  private readonly waiting = new Set<(handler: WorkspaceHandler) => void>();
  private readonly cancelWaiting = new Set<() => void>();
  readonly selectedBookId = signal<number | null>(null);
  readonly pageContext = signal<WorkspacePage | null>(null);
  readonly activity = signal('');
  constructor() {
    this.boundary.resets.pipe(takeUntilDestroyed()).subscribe(() => {
      this.epoch++;
      this.selectedBookId.set(null);
      this.activity.set('');
      for (const cancel of this.cancelWaiting) cancel();
      this.cancelWaiting.clear();
    });
  }
  register(handler: WorkspaceHandler, openHome: () => void = () => undefined): () => void {
    this.handler = handler;
    this.openHome = openHome;
    for (const ready of this.waiting) ready(handler);
    this.waiting.clear();
    return () => {
      if (this.handler === handler) {
        this.handler = null;
        this.openHome = null;
        this.selectedBookId.set(null);
        this.pageContext.set(null);
      }
    };
  }
  async execute(step: AssistantStep, runId: number): Promise<void> {
    const epoch = this.epoch;
    try {
      await this.executeView(step, runId, epoch);
    } finally {
      if (epoch === this.epoch) this.activity.set('');
    }
  }
  private async executeView(step: AssistantStep, runId: number, epoch: number): Promise<void> {
    this.requireCurrent(epoch);
    if (!this.router) throw new Error('Application navigation is not available.');
    if (
      step.executor !== 'FRONTEND' ||
      !['OPEN_HOME', 'OPEN_BOOK', 'VIEW_PDF', 'SHOW_TOPICS'].includes(step.actionKey)
    )
      throw new Error('This frontend action is not registered.');
    const keys = Object.keys(step.arguments);
    if (step.actionKey === 'OPEN_HOME') {
      if (keys.length) throw new Error('Home navigation does not accept additional inputs.');
      this.activity.set('Opening Home.');
      await this.navigateHome(epoch);
      await this.ready();
      this.requireCurrent(epoch);
      this.openHome?.();
      this.selectedBookId.set(null);
      return;
    }
    const id = step.arguments['bookId'];
    if (keys.length !== 1 || typeof id !== 'number' || !Number.isSafeInteger(id) || id <= 0)
      throw new Error('Choose a valid book before opening its view.');
    if (
      !Number.isSafeInteger(runId) ||
      runId <= 0 ||
      !Number.isSafeInteger(step.id) ||
      step.id <= 0
    )
      throw new Error('A claimed assistant step is required.');
    this.activity.set('Checking access to the selected book.');
    const book = await firstValueFrom(
      this.api.book(id, runId, step.id).pipe(takeUntil(this.boundary.resets)),
    );
    this.requireCurrent(epoch);
    if (book.bookId !== id) throw new Error('The selected book no longer matches this request.');
    await this.navigateHome(epoch);
    const handler = await this.ready();
    this.requireCurrent(epoch);
    this.activity.set(
      step.actionKey === 'VIEW_PDF'
        ? `Loading the PDF viewer for ${book.bookName}.`
        : `Opening ${book.bookName}.`,
    );
    await handler(step.actionKey as BookViewAction, book);
    this.requireCurrent(epoch);
    this.selectedBookId.set(book.bookId);
  }
  private async navigateHome(epoch: number): Promise<void> {
    this.requireCurrent(epoch);
    if (this.router!.url.split(/[?#]/)[0] !== '/') {
      this.activity.set('Navigating to the library.');
      if (!(await this.router!.navigateByUrl('/')))
        throw new Error('Home navigation did not complete.');
      this.requireCurrent(epoch);
    }
  }
  private ready(): Promise<WorkspaceHandler> {
    if (this.handler) return Promise.resolve(this.handler);
    return new Promise((resolve, reject) => {
      const cancel = () => {
        clearTimeout(timer);
        this.waiting.delete(complete);
        this.cancelWaiting.delete(cancel);
        reject(new Error('The account changed before the requested view opened.'));
      };
      const complete = (handler: WorkspaceHandler) => {
        clearTimeout(timer);
        this.waiting.delete(complete);
        this.cancelWaiting.delete(cancel);
        resolve(handler);
      };
      const timer = setTimeout(() => {
        this.waiting.delete(complete);
        this.cancelWaiting.delete(cancel);
        reject(new Error('The library view did not become ready.'));
      }, 15000);
      this.waiting.add(complete);
      this.cancelWaiting.add(cancel);
    });
  }
  private requireCurrent(epoch: number): void {
    if (epoch !== this.epoch)
      throw new Error('The account changed before the requested view opened.');
  }
}
