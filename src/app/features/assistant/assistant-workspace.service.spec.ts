import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Router } from '@angular/router';
import { AssistantWorkspaceService } from './assistant-workspace.service';
import type { AssistantStep } from './assistant-api.service';
import type { Book } from '../books/models/book.models';
import { AuthBoundaryService } from '../user/services/auth-boundary.service';

const book: Book = {
  bookId: 17,
  bookName: 'XYZ',
  bookType: 'Reference',
  authorName: null,
  bookDetails: null,
  totalPages: 5,
  bookUploadId: 9,
  createdAt: null,
  updatedAt: null,
  authorDetails: null,
  topicCount: 0,
  topics: [],
};
const action = (
  key = 'VIEW_PDF',
  args: Record<string, unknown> = { bookId: 17 },
): AssistantStep => ({
  id: 4,
  stepNo: 1,
  actionKey: key,
  actionVersion: 1,
  executor: 'FRONTEND',
  arguments: args,
  status: 'RUNNING',
});

describe('Registered assistant frontend handlers', () => {
  let http: HttpTestingController;
  let workspace: AssistantWorkspaceService;
  let router: { url: string; navigateByUrl: ReturnType<typeof vi.fn> };
  beforeEach(() => {
    router = {
      url: '/user/profile',
      navigateByUrl: vi.fn(async () => {
        router.url = '/';
        return true;
      }),
    };
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: Router, useValue: router },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    workspace = TestBed.inject(AssistantWorkspaceService);
  });
  afterEach(() => http.verify());
  it('uses the authorized real record and opens only the requested PDF operation', async () => {
    const handler = vi.fn(async () => undefined);
    workspace.register(handler);
    const work = workspace.execute(action(), 41);
    http.expectOne('/api/assistant/books/17?runId=41&stepId=4').flush(book);
    await work;
    expect(router.navigateByUrl).toHaveBeenCalledExactlyOnceWith('/');
    expect(handler).toHaveBeenCalledExactlyOnceWith('VIEW_PDF', book);
    expect(workspace.selectedBookId()).toBe(17);
    http.expectNone((request) => request.url.includes('topics') || request.url.includes('search'));
  });
  it('reports actual PDF loading until the routed viewer confirms readiness', async () => {
    let ready!: () => void;
    workspace.register(() => new Promise<void>((resolve) => (ready = resolve)));
    const work = workspace.execute(action(), 41);
    expect(workspace.activity()).toContain('Checking access');
    http.expectOne('/api/assistant/books/17?runId=41&stepId=4').flush(book);
    for (let i = 0; i < 5; i++) await Promise.resolve();
    expect(workspace.activity()).toBe('Loading the PDF viewer for XYZ.');
    expect(workspace.selectedBookId()).toBeNull();
    ready();
    await work;
    expect(workspace.activity()).toBe('');
    expect(workspace.selectedBookId()).toBe(17);
  });
  it('waits for the routed library registration instead of losing an action during navigation', async () => {
    const work = workspace.execute(action('SHOW_TOPICS'), 41);
    http.expectOne('/api/assistant/books/17?runId=41&stepId=4').flush(book);
    await Promise.resolve();
    await Promise.resolve();
    const handler = vi.fn(async () => undefined);
    workspace.register(handler);
    await work;
    expect(handler).toHaveBeenCalledExactlyOnceWith('SHOW_TOPICS', book);
  });
  it('does not navigate or invent a book when the resource check fails', async () => {
    const handler = vi.fn();
    workspace.register(handler);
    const work = workspace.execute(action(), 41);
    const failure = expect(work).rejects.toBeTruthy();
    http
      .expectOne('/api/assistant/books/17?runId=41&stepId=4')
      .flush({ detail: 'Not found' }, { status: 404, statusText: 'Not found' });
    await failure;
    expect(router.navigateByUrl).not.toHaveBeenCalled();
    expect(handler).not.toHaveBeenCalled();
    expect(workspace.selectedBookId()).toBeNull();
  });
  it('cancels a pending book lookup when the account changes before opening a view', async () => {
    const handler = vi.fn();
    workspace.register(handler);
    const work = workspace.execute(action(), 41);
    const failure = expect(work).rejects.toBeTruthy();
    const request = http.expectOne('/api/assistant/books/17?runId=41&stepId=4');
    TestBed.inject(AuthBoundaryService).reset();
    await failure;
    expect(request.cancelled).toBe(true);
    expect(handler).not.toHaveBeenCalled();
    expect(router.navigateByUrl).not.toHaveBeenCalled();
    expect(workspace.selectedBookId()).toBeNull();
  });
  it('invalidates an old waiting action before a new account registers its library view', async () => {
    const work = workspace.execute(action(), 41);
    const failure = expect(work).rejects.toThrow('account changed');
    http.expectOne('/api/assistant/books/17?runId=41&stepId=4').flush(book);
    for (let i = 0; i < 5; i++) await Promise.resolve();
    TestBed.inject(AuthBoundaryService).reset();
    workspace.register(vi.fn());
    await failure;
    expect(workspace.selectedBookId()).toBeNull();
  });
  it('rejects unregistered actions, guessed invalid IDs and extra navigation inputs before side effects', async () => {
    await expect(workspace.execute(action('RUN_SQL', { sql: 'select 1' }), 41)).rejects.toThrow(
      'not registered',
    );
    await expect(workspace.execute(action('VIEW_PDF', { bookId: -1 }), 41)).rejects.toThrow(
      'valid book',
    );
    await expect(
      workspace.execute(action('OPEN_HOME', { target: '/user/users' }), 41),
    ).rejects.toThrow('additional inputs');
    http.expectNone(() => true);
    expect(router.navigateByUrl).not.toHaveBeenCalled();
  });
  it('opens Home without fetching unrelated books or topics and closes the current view', async () => {
    const handler = vi.fn(),
      home = vi.fn();
    workspace.register(handler, home);
    workspace.selectedBookId.set(17);
    await workspace.execute(action('OPEN_HOME', {}), 41);
    expect(router.navigateByUrl).toHaveBeenCalledExactlyOnceWith('/');
    expect(home).toHaveBeenCalledOnce();
    expect(handler).not.toHaveBeenCalled();
    expect(workspace.selectedBookId()).toBeNull();
    http.expectNone(() => true);
  });
  it('allows an action on an already-open Home route without treating ignored navigation as failure', async () => {
    router.url = '/';
    router.navigateByUrl.mockResolvedValue(false);
    const handler = vi.fn(async () => undefined);
    workspace.register(handler);
    const work = workspace.execute(action('OPEN_BOOK'), 41);
    http.expectOne('/api/assistant/books/17?runId=41&stepId=4').flush(book);
    await work;
    expect(router.navigateByUrl).not.toHaveBeenCalled();
    expect(handler).toHaveBeenCalledExactlyOnceWith('OPEN_BOOK', book);
  });
});
