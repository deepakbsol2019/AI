import { TestBed } from '@angular/core/testing';
import { signal } from '@angular/core';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { NavigationEnd, Router } from '@angular/router';
import { Subject } from 'rxjs';
import { AssistantService } from './assistant.service';
import { AssistantRun, AssistantStep } from './assistant-api.service';
import { AssistantWorkspaceService } from './assistant-workspace.service';
import { AuthSessionService } from '../user/services/auth-session.service';
import { AuthBoundaryService } from '../user/services/auth-boundary.service';

const step: AssistantStep = {
  id: 81,
  stepNo: 1,
  actionKey: 'VIEW_PDF',
  actionVersion: 1,
  executor: 'FRONTEND',
  arguments: { bookId: 17 },
  status: 'DISPATCHED',
};
const view = (overrides: Partial<AssistantRun> = {}): AssistantRun => ({
  id: 41,
  requestKey: 'fixture',
  status: 'RUNNING',
  message: 'Opening the requested PDF.',
  steps: [step],
  history: [],
  ...overrides,
});
const permissions = {
  available: true,
  manage: false,
  actions: [{ actionKey: 'VIEW_PDF', version: 1, executor: 'FRONTEND', description: 'Open PDF' }],
};

describe('Global assistant run coordination', () => {
  let http: HttpTestingController;
  let service: AssistantService;
  let events: Subject<unknown>;
  let user: ReturnType<typeof signal<{ userId: number; tenantId: number } | null>>;
  let execute: ReturnType<typeof vi.fn>;
  let workspace: {
    execute: ReturnType<typeof vi.fn>;
    selectedBookId: ReturnType<typeof signal<number | null>>;
    pageContext: ReturnType<typeof signal<any>>;
    activity: ReturnType<typeof signal<string>>;
  };
  beforeEach(async () => {
    events = new Subject();
    user = signal({ userId: 7, tenantId: 3 });
    execute = vi.fn(async () => undefined);
    workspace = {
      execute,
      selectedBookId: signal<number | null>(null),
      pageContext: signal(null),
      activity: signal(''),
    };
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: AuthSessionService, useValue: { user } },
        { provide: Router, useValue: { url: '/user/profile', events } },
        { provide: AssistantWorkspaceService, useValue: workspace },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    service = TestBed.inject(AssistantService);
    TestBed.tick();
    http.expectOne('/api/assistant/capabilities').flush(permissions);
    await Promise.resolve();
  });
  afterEach(() => {
    vi.useRealTimers();
    http.verify();
    TestBed.resetTestingModule();
  });
  const settle = async () => {
    for (let i = 0; i < 5; i++) await Promise.resolve();
  };

  it('sends the actual CSV tab and selected book context without copying search results', async () => {
    workspace.pageContext.set({ page: '/', pageTitle: 'Home', activeTab: 'CSV / Excel' });
    events.next(new NavigationEnd(4, '/', '/'));
    http.expectOne('/api/assistant/capabilities').flush(permissions);
    TestBed.tick();
    service.draft.set('View the Java book');
    const work = service.submit();
    const request = http.expectOne('/api/assistant/runs?background=true');
    expect(request.request.body.uiContext).toEqual({
      page: '/',
      pageTitle: 'Home',
      activeTab: 'CSV / Excel',
    });
    request.flush(
      view({ requestKey: request.request.body.requestKey, status: 'SUCCEEDED', steps: [] }),
    );
    await work;
  });

  it('keeps separate idle page conversations and drafts in memory', () => {
    service.messages.set([{ kind: 'assistant', text: 'Profile help' }]);
    service.draft.set('My profile question');
    events.next(new NavigationEnd(4, '/', '/'));
    http.expectOne('/api/assistant/capabilities').flush(permissions);
    TestBed.tick();
    expect(service.messages()).toEqual([]);
    expect(service.draft()).toBe('');
    service.draft.set('Find Java');
    events.next(new NavigationEnd(5, '/user/profile', '/user/profile'));
    TestBed.tick();
    expect(service.messages()).toEqual([{ kind: 'assistant', text: 'Profile help' }]);
    expect(service.draft()).toBe('My profile question');
  });

  it('keeps waiting book choices on their original tab and starts a fresh request on the CSV tab', async () => {
    workspace.pageContext.set({ page: '/', pageTitle: 'Home', activeTab: 'PDF' });
    events.next(new NavigationEnd(4, '/', '/'));
    http.expectOne('/api/assistant/capabilities').flush(permissions);
    TestBed.tick();
    service.draft.set('View Java');
    const original = service.submit();
    const initial = http.expectOne('/api/assistant/runs?background=true');
    const choices = [
      { bookId: 17, bookName: 'Java basics' },
      { bookId: 22, bookName: 'Advanced Java' },
    ];
    initial.flush(
      view({
        requestKey: initial.request.body.requestKey,
        status: 'WAITING_USER',
        steps: [],
        message: 'Select a book.',
        choices,
      }),
    );
    await original;
    workspace.pageContext.set({ page: '/', pageTitle: 'Home', activeTab: 'CSV / Excel' });
    TestBed.tick();
    expect(service.run()).toBeNull();
    service.draft.set('Find the accounting PDF');
    const csv = service.submit();
    const request = http.expectOne('/api/assistant/runs?background=true');
    expect(request.request.body.uiContext.activeTab).toBe('CSV / Excel');
    http.expectNone('/api/assistant/runs/41/continue?background=true');
    request.flush(
      view({
        id: 42,
        requestKey: request.request.body.requestKey,
        status: 'SUCCEEDED',
        steps: [],
        message: 'Search completed.',
      }),
    );
    await csv;
    workspace.pageContext.set({ page: '/', pageTitle: 'Home', activeTab: 'PDF' });
    TestBed.tick();
    expect(service.run()?.id).toBe(41);
    expect(service.run()?.status).toBe('WAITING_USER');
    expect(service.run()?.choices).toEqual(choices);
  });

  it('keeps completed progress visible after navigation and scopes the next request to its current page', async () => {
    service.draft.set('Profile request');
    const first = service.submit();
    const initial = http.expectOne('/api/assistant/runs?background=true');
    events.next(new NavigationEnd(4, '/', '/'));
    http.expectOne('/api/assistant/capabilities').flush(permissions);
    TestBed.tick();
    initial.flush(
      view({
        requestKey: initial.request.body.requestKey,
        status: 'SUCCEEDED',
        steps: [],
        message: 'First request completed.',
      }),
    );
    await first;
    expect(service.messages().some((item) => item.text === 'Profile request')).toBe(true);
    service.draft.set('Find Java on Home');
    const next = service.submit();
    const request = http.expectOne('/api/assistant/runs?background=true');
    expect(request.request.body.uiContext.page).toBe('/');
    expect(service.messages()).toEqual([{ kind: 'user', text: 'Find Java on Home' }]);
    request.flush(
      view({
        requestKey: request.request.body.requestKey,
        status: 'SUCCEEDED',
        steps: [],
        message: 'Second request completed.',
      }),
    );
    await next;
    events.next(new NavigationEnd(5, '/user/profile', '/user/profile'));
    http.expectOne('/api/assistant/capabilities').flush(permissions);
    TestBed.tick();
    expect(service.messages().some((item) => item.text === 'Profile request')).toBe(true);
    expect(service.messages().some((item) => item.text === 'Find Java on Home')).toBe(false);
  });

  it('polls actual backend progress while the model searches and stops for real book choices', async () => {
    vi.useFakeTimers();
    service.draft.set('View Java');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(
      view({
        requestKey: start.request.body.requestKey,
        steps: [],
        processing: true,
        progress: [{ sequence: 1, code: 'SEARCHING', message: 'Searching your accessible books.' }],
      }),
    );
    await settle();
    expect(service.busy()).toBe(true);
    expect(service.run()?.progress?.[0].code).toBe('SEARCHING');
    expect(execute).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(450);
    http.expectOne('/api/assistant/runs/41').flush(
      view({
        status: 'WAITING_USER',
        steps: [],
        processing: false,
        message: 'Several books match. Select the intended book.',
        choices: [
          { bookId: 17, bookName: 'Java basics' },
          { bookId: 22, bookName: 'Advanced Java' },
        ],
        progress: [
          { sequence: 1, code: 'SEARCHING', message: 'Searching your accessible books.' },
          { sequence: 2, code: 'RESULTS_FOUND', message: 'Found 2 matching books.' },
        ],
      }),
    );
    await work;
    expect(service.busy()).toBe(false);
    expect(service.run()?.progress).toHaveLength(2);
    expect(service.run()?.choices?.map((book) => book.bookId)).toEqual([17, 22]);
    await vi.advanceTimersByTimeAsync(1000);
    http.expectNone('/api/assistant/runs/41');
  });

  it('cancels progress polling when the account boundary resets', async () => {
    vi.useFakeTimers();
    service.draft.set('Find Java');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(view({ requestKey: start.request.body.requestKey, steps: [], processing: true }));
    await settle();
    TestBed.inject(AuthBoundaryService).reset();
    await work;
    await vi.advanceTimersByTimeAsync(1000);
    http.expectNone('/api/assistant/runs/41');
    expect(service.run()).toBeNull();
    expect(execute).not.toHaveBeenCalled();
  });

  it('shows no launcher access and sends no model request without assistant-use permission', async () => {
    const refresh = service.refreshCapabilities();
    http
      .expectOne('/api/assistant/capabilities')
      .flush({ available: false, manage: false, actions: [] });
    await refresh;
    service.draft.set('Open the hidden action VIEW_PDF');
    await service.open();
    await service.submit();
    expect(service.capabilities()?.available).toBe(false);
    expect(service.opened()).toBe(false);
    expect(service.run()).toBeNull();
    http.expectNone('/api/assistant/runs?background=true');
    expect(execute).not.toHaveBeenCalled();
  });
  it('closes an immediately opened panel if fresh capability access has been revoked', async () => {
    const opening = service.open();
    expect(service.opened()).toBe(true);
    http
      .expectOne('/api/assistant/capabilities')
      .flush({ detail: 'Assistant access was revoked' }, { status: 403, statusText: 'Forbidden' });
    await opening;
    expect(service.opened()).toBe(false);
    expect(service.capabilities()).toBeNull();
    expect(execute).not.toHaveBeenCalled();
  });
  it('keeps one request across route changes, close and minimize, and acknowledges only actual UI completion', async () => {
    let finish!: () => void;
    execute.mockImplementation(() => new Promise<void>((resolve) => (finish = resolve)));
    service.opened.set(true);
    service.draft.set('Show the XYZ PDF');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    expect(service.draft()).toBe('');
    expect(service.messages()[0].text).toBe('Show the XYZ PDF');
    expect(service.busy()).toBe(true);
    service.draft.set('another request');
    await service.submit();
    http.expectNone('/api/assistant/runs?background=true');
    service.minimize();
    service.close();
    events.next(new NavigationEnd(2, '/', '/'));
    http.expectOne('/api/assistant/capabilities').flush(permissions);
    expect(service.busy()).toBe(true);
    expect(service.opened()).toBe(false);
    start.flush(view({ requestKey: start.request.body.requestKey }));
    await settle();
    const claim = http.expectOne('/api/assistant/runs/41/steps/81/claim');
    expect(claim.request.body).toEqual({ actionKey: 'VIEW_PDF', actionVersion: 1 });
    claim.flush(view({ steps: [{ ...step, status: 'RUNNING' }] }));
    await settle();
    expect(execute).toHaveBeenCalledExactlyOnceWith({ ...step, status: 'RUNNING' }, 41);
    http.expectNone('/api/assistant/runs/41/steps/81/ack?background=true');
    finish();
    await settle();
    const ack = http.expectOne('/api/assistant/runs/41/steps/81/ack?background=true');
    expect(ack.request.body.status).toBe('SUCCEEDED');
    ack.flush(
      view({
        status: 'SUCCEEDED',
        steps: [{ ...step, status: 'SUCCEEDED' }],
        history: [
          {
            stepId: 81,
            actionOrder: 1,
            actionLabel: 'PDF viewer opened',
            actionInput: { bookId: 17 },
          },
        ],
      }),
    );
    await work;
    expect(service.run()?.history).toHaveLength(1);
    expect(service.draft()).toBe('another request');
    expect(service.busy()).toBe(false);
  });
  it('refreshes revoked access after a protected 403 and hides the launcher without dispatch', async () => {
    service.opened.set(true);
    service.draft.set('Show XYZ');
    const work = service.submit();
    http
      .expectOne('/api/assistant/runs?background=true')
      .flush({ detail: 'Assistant access was revoked' }, { status: 403, statusText: 'Forbidden' });
    await settle();
    http
      .expectOne('/api/assistant/capabilities')
      .flush({ available: false, manage: false, actions: [] });
    await work;
    expect(service.capabilities()?.available).toBe(false);
    expect(service.opened()).toBe(false);
    expect(execute).not.toHaveBeenCalled();
    expect(service.run()).toBeNull();
  });
  it('deduplicates a lost POST response using the original request key without duplicating displayed input', async () => {
    service.draft.set('Open Home');
    const initial = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    const key = start.request.body.requestKey;
    start.flush({ detail: 'Connection interrupted' }, { status: 503, statusText: 'Unavailable' });
    await initial;
    expect(service.error()).toContain('Connection interrupted');
    expect(service.messages().filter((item) => item.kind === 'user')).toHaveLength(1);
    const retry = service.retry();
    const same = http.expectOne('/api/assistant/runs?background=true');
    expect(same.request.body.requestKey).toBe(key);
    same.flush(view({ requestKey: key, status: 'SUCCEEDED', steps: [], message: 'Home opened.' }));
    await retry;
    expect(service.messages().filter((item) => item.kind === 'user')).toHaveLength(1);
    expect(execute).not.toHaveBeenCalled();
  });
  it('refreshes an existing in-flight request returned by UUID retry without posting or dispatching it again', async () => {
    service.draft.set('Find XYZ');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(
      view({
        requestKey: start.request.body.requestKey,
        status: 'PENDING',
        steps: [],
        message: 'This request is still processing.',
      }),
    );
    await work;
    expect(service.busy()).toBe(false);
    expect(service.run()?.status).toBe('PENDING');
    const refresh = service.retry();
    http.expectNone('/api/assistant/runs?background=true');
    http.expectOne('/api/assistant/runs/41').flush(
      view({
        status: 'SUCCEEDED',
        steps: [],
        message: 'Books found.',
        results: [{ bookId: 17, bookName: 'XYZ' }],
      }),
    );
    await refresh;
    expect(service.run()?.status).toBe('SUCCEEDED');
    expect(execute).not.toHaveBeenCalled();
  });
  it('rejects an unadvertised action before claim, UI execution or success acknowledgment', async () => {
    service.draft.set('Show topics');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(
      view({
        requestKey: start.request.body.requestKey,
        steps: [{ ...step, actionKey: 'SHOW_TOPICS' }],
      }),
    );
    await work;
    expect(service.error()).toContain('no longer have access');
    expect(execute).not.toHaveBeenCalled();
    http.expectNone((request) => request.url.endsWith('/claim') || request.url.endsWith('/ack'));
  });
  it('retries only the acknowledgment after its response is lost and never repeats the UI action', async () => {
    service.draft.set('Show PDF');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(view({ requestKey: start.request.body.requestKey }));
    await settle();
    http
      .expectOne('/api/assistant/runs/41/steps/81/claim')
      .flush(view({ steps: [{ ...step, status: 'RUNNING' }] }));
    await settle();
    http
      .expectOne('/api/assistant/runs/41/steps/81/ack?background=true')
      .flush({ detail: 'Acknowledgment unavailable' }, { status: 503, statusText: 'Unavailable' });
    await work;
    expect(execute).toHaveBeenCalledOnce();
    const retry = service.retry();
    http.expectNone((request) => request.url.endsWith('/claim'));
    http
      .expectOne('/api/assistant/runs/41/steps/81/ack?background=true')
      .flush(view({ status: 'SUCCEEDED', steps: [{ ...step, status: 'SUCCEEDED' }] }));
    await retry;
    expect(execute).toHaveBeenCalledOnce();
    expect(service.run()?.status).toBe('SUCCEEDED');
  });
  it('reports an actual UI failure without creating successful completion', async () => {
    execute.mockRejectedValue(new Error('PDF data is unavailable'));
    service.draft.set('Show PDF');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(view({ requestKey: start.request.body.requestKey }));
    await settle();
    http
      .expectOne('/api/assistant/runs/41/steps/81/claim')
      .flush(view({ steps: [{ ...step, status: 'RUNNING' }] }));
    await settle();
    const ack = http.expectOne('/api/assistant/runs/41/steps/81/ack?background=true');
    expect(ack.request.body.status).toBe('FAILED');
    ack.flush(view({ status: 'FAILED', steps: [{ ...step, status: 'FAILED' }], history: [] }));
    await work;
    expect(service.error()).toContain('PDF data is unavailable');
    expect(service.run()?.history).toEqual([]);
  });
  it('asks for actual target selection and submits only a displayed book choice', async () => {
    service.draft.set('Show XYZ');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(
      view({
        requestKey: start.request.body.requestKey,
        status: 'WAITING_USER',
        steps: [],
        message: 'Which book?',
        choices: [
          { bookId: 17, bookName: 'XYZ one' },
          { bookId: 22, bookName: 'XYZ two' },
        ],
      }),
    );
    await work;
    await service.choose(999);
    http.expectNone('/api/assistant/runs/41/continue?background=true');
    const choose = service.choose(22);
    const continuation = http.expectOne('/api/assistant/runs/41/continue?background=true');
    expect(continuation.request.body).toEqual({ bookId: 22 });
    const chosen = { ...step, arguments: { bookId: 22 } };
    continuation.flush(view({ steps: [chosen] }));
    await settle();
    http
      .expectOne('/api/assistant/runs/41/steps/81/claim')
      .flush(view({ steps: [{ ...chosen, status: 'RUNNING' }] }));
    await settle();
    expect(execute).toHaveBeenCalledExactlyOnceWith({ ...chosen, status: 'RUNNING' }, 41);
    const ack = http.expectOne('/api/assistant/runs/41/steps/81/ack?background=true');
    expect(ack.request.body.status).toBe('SUCCEEDED');
    ack.flush(
      view({
        status: 'SUCCEEDED',
        steps: [{ ...chosen, status: 'SUCCEEDED' }],
        message: 'PDF viewer opened.',
      }),
    );
    await choose;
  });
  it('does not redispatch an already running step returned after a lost client session', async () => {
    service.draft.set('Show PDF');
    const work = service.submit();
    const start = http.expectOne('/api/assistant/runs?background=true');
    start.flush(
      view({ requestKey: start.request.body.requestKey, steps: [{ ...step, status: 'RUNNING' }] }),
    );
    await work;
    expect(service.error()).toContain('will not be executed again');
    expect(execute).not.toHaveBeenCalled();
    http.expectNone((request) => request.url.endsWith('/claim') || request.url.endsWith('/ack'));
  });
  it('clears transient output and cancels old-account work on identity reset', async () => {
    service.draft.set('Show PDF');
    const work = service.submit();
    const request = http.expectOne('/api/assistant/runs?background=true');
    TestBed.inject(AuthBoundaryService).reset();
    user.set(null);
    TestBed.tick();
    await work;
    expect(request.cancelled).toBe(true);
    expect(service.run()).toBeNull();
    expect(service.messages()).toEqual([]);
    expect(service.capabilities()).toBeNull();
    expect(service.busy()).toBe(false);
    expect(execute).not.toHaveBeenCalled();
  });
});
