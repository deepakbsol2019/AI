import { Component, input } from '@angular/core';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { ApplicationLayoutComponent } from '../../layout/application-layout/application-layout.component';
import { AuthBoundaryService } from '../user/services/auth-boundary.service';
import { BACKGROUND_AUTH_REQUEST } from '../user/security/background-auth.context';
import { AiHelpComponent } from './ai-help.component';
import { ChatMessage, ChatPage, ChatProcessingStatus } from './ai-help-api.service';

@Component({ selector: 'app-application-layout', template: '<ng-content />' })
class LayoutStub {
  readonly libraryControls = input(false);
  readonly fullPageWorkspace = input(false);
}

const first: ChatPage = {
  pageId: 11,
  name: 'Chat 1',
  description: null,
  revision: 0,
  createdAt: '2026-11-28T00:00:00Z',
  updatedAt: '2026-11-28T00:00:00Z',
};
const second: ChatPage = { ...first, pageId: 22, name: 'Chat 2' };
const message = (pageId = 11, messageId = 1, content = 'Saved context'): ChatMessage => ({
  pageId,
  messageId,
  content,
  senderRole: 'USER',
  createdAt: first.createdAt,
  messageOrder: messageId,
});

describe('Persistent full-page AI Help', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<AiHelpComponent>;
  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
    });
    TestBed.overrideComponent(AiHelpComponent, {
      remove: { imports: [ApplicationLayoutComponent] },
      add: { imports: [LayoutStub] },
    });
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => {
    try {
      http.verify();
    } finally {
      fixture?.destroy();
      vi.useRealTimers();
      vi.restoreAllMocks();
      vi.unstubAllGlobals();
    }
  });

  async function tick(): Promise<void> {
    for (let index = 0; index < 8; index++) await Promise.resolve();
    fixture.detectChanges();
  }
  function windowResponse(
    pageId: number,
    messages: ChatMessage[] = [],
    hasOlder = false,
    revision = 0,
  ) {
    return {
      pageId,
      revision,
      messages,
      number: 0,
      size: 50,
      totalElements: hasOlder ? messages.length + 50 : messages.length,
      totalPages: hasOlder ? 2 : 1,
      hasOlder,
    };
  }
  function processingResponse(
    pageId = 11,
    overrides: Partial<ChatProcessingStatus> = {},
  ): ChatProcessingStatus {
    return {
      pageId,
      revision: 0,
      processing: false,
      requestId: null,
      startedAt: null,
      elapsedSeconds: 0,
      message: 'No request is processing.',
      ...overrides,
    };
  }
  async function setup(
    messages: ChatMessage[] = [],
    lastSelectedPageId = 11,
    hasOlder = false,
    processing: Partial<ChatProcessingStatus> = {},
  ): Promise<AiHelpComponent> {
    fixture = TestBed.createComponent(AiHelpComponent);
    fixture.detectChanges();
    http.expectOne('/api/ai-help/pages').flush({ pages: [first, second], lastSelectedPageId });
    await tick();
    http
      .expectOne(`/api/ai-help/pages/${lastSelectedPageId}/messages?page=0&size=50`)
      .flush(windowResponse(lastSelectedPageId, messages, hasOlder));
    await tick();
    http
      .expectOne(`/api/ai-support/pages/${lastSelectedPageId}/processing`)
      .flush(processingResponse(lastSelectedPageId, processing));
    await tick();
    await fixture.whenStable();
    fixture.detectChanges();
    return fixture.componentInstance;
  }
  async function switchTo(page: ChatPage, messages: ChatMessage[] = []): Promise<void> {
    void fixture.componentInstance.selectPage(page);
    fixture.detectChanges();
    const selection = http.expectOne('/api/ai-help/selection');
    expect(selection.request.method).toBe('PUT');
    expect(selection.request.body).toEqual({ pageId: page.pageId });
    selection.flush(page);
    await tick();
    http
      .expectOne(`/api/ai-help/pages/${page.pageId}/messages?page=0&size=50`)
      .flush(windowResponse(page.pageId, messages));
    await tick();
    http
      .expectOne(`/api/ai-support/pages/${page.pageId}/processing`)
      .flush(processingResponse(page.pageId));
    await tick();
  }
  async function prepareAction(
    component: AiHelpComponent,
    arguments_: Record<string, unknown> = { uploadId: 7 },
  ): Promise<string> {
    component.setDraft('Delete upload 7');
    void component.send();
    const request = http.expectOne('/api/ai-support/chat');
    request.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'Delete upload 7'),
      assistantMessage: {
        ...message(11, 2, 'Please confirm deletion of upload 7.'),
        senderRole: 'ASSISTANT',
      },
      acknowledgment: 'Review the action before confirming.',
      assistantStatus: 'CONFIRMATION_REQUIRED',
      confirmation: {
        token: 'server-bound-confirmation',
        tool: 'deleteUploadedFile',
        arguments: arguments_,
        summary: 'Permanently delete upload 7 and its stored files.',
      },
    });
    await tick();
    return request.request.body.clientMessageId;
  }

  it('restores only the selected chat in a full workspace without redundant headings or close controls', async () => {
    const component = await setup([message(22, 3, 'Only second chat')], 22);
    expect(component.selectedId()).toBe(22);
    expect(fixture.nativeElement.querySelector('[role="log"]').textContent).toContain(
      'Only second chat',
    );
    http.expectNone((request) => request.url.includes('/pages/11/messages'));
    expect(fixture.nativeElement.querySelector('a[aria-label^=\x22Close AI Help\x22]')).toBeNull();
    expect(fixture.nativeElement.querySelector('.chat-workspace')).not.toBeNull();
    expect(fixture.nativeElement.querySelector('.help-trigger')).toBeNull();
    expect(fixture.nativeElement.querySelector('h1')).toBeNull();
    expect(fixture.nativeElement.querySelector('.chat-note')).toBeNull();
    expect(fixture.nativeElement.querySelector('textarea').rows).toBe(4);
    expect(fixture.debugElement.children[0].componentInstance.fullPageWorkspace()).toBe(true);
  });

  it('keeps persisted processing state without adding loading controls or blocking a fresh draft', async () => {
    const component = await setup([message()], 11, false, {
      processing: true,
      requestId: 'orphaned-request',
    });
    component.setDraft('A new question');
    fixture.detectChanges();
    expect(component.serverBusy()).toBe(true);
    expect(fixture.nativeElement.querySelector('.send-chat').disabled).toBe(false);
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    expect(
      fixture.nativeElement.querySelector('[aria-label="Request processing status"]'),
    ).toBeNull();
    const buttons = [...fixture.nativeElement.querySelectorAll('button')] as HTMLButtonElement[];
    expect(
      buttons.some((button) =>
        /Stop waiting|End Conversation|Recover chat/.test(button.textContent ?? ''),
      ),
    ).toBe(false);
    http.expectNone('/api/ai-support/chat');
    http.expectNone((request) => request.url.endsWith('/recover'));
  });

  it('keeps a failed conflict bubble and clears its spinner while status remains busy', async () => {
    const component = await setup([message()]);
    component.setDraft('A waiting question');
    void component.send();
    http
      .expectOne('/api/ai-support/chat')
      .flush(
        { detail: 'A request is already processing in this chat.' },
        { status: 409, statusText: 'Conflict' },
      );
    await tick();
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    http
      .expectOne('/api/ai-support/pages/11/processing')
      .flush(processingResponse(11, { processing: true, requestId: 'earlier-request' }));
    await tick();
    expect(component.draft()).toBe('');
    expect(component.messages().map((item) => item.content)).toEqual([
      'Saved context',
      'A waiting question',
    ]);
    expect(component.serverBusy()).toBe(true);
    expect(component.error()).toContain('already processing');
    expect(component.sending().size).toBe(0);
    component.setDraft('Next valid question');
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('.send-chat').disabled).toBe(false);
    void component.checkProcessing();
    http
      .expectOne('/api/ai-support/pages/11/processing')
      .flush(processingResponse(11, { processing: true, requestId: 'earlier-request' }));
    await tick();
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    http.expectNone('/api/ai-support/chat');
    http.expectNone((request) => request.method === 'DELETE');
  });
  it('fences a local pending HTTP request when another client has recovered the page', async () => {
    const component = await setup([message()]);
    component.setDraft('Old local request');
    void component.send();
    const old = http.expectOne('/api/ai-support/chat');
    component.setDraft('Keep my newer draft');
    void component.checkProcessing();
    http
      .expectOne('/api/ai-support/pages/11/processing')
      .flush(processingResponse(11, { revision: 1 }));
    await tick();
    http
      .expectOne('/api/ai-help/pages/11/messages?page=0&size=50')
      .flush(windowResponse(11, [message()], false, 1));
    await tick();
    expect(component.sending().size).toBe(0);
    expect(component.selected()?.revision).toBe(1);
    expect(component.draft()).toBe('Keep my newer draft');
    void component.send();
    const fresh = http.expectOne('/api/ai-support/chat');
    expect(fresh.request.body.revision).toBe(1);
    old.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 3, 'Old local request'),
      assistantStatus: 'COMPLETED',
      acknowledgment: 'Old',
    });
    await tick();
    expect(component.sending().has(11)).toBe(true);
    expect(component.messages().map((item) => item.content)).toEqual([
      'Saved context',
      'Keep my newer draft',
    ]);
    fresh.flush({
      pageId: 11,
      revision: 1,
      message: message(11, 4, 'Keep my newer draft'),
      assistantStatus: 'COMPLETED',
      acknowledgment: 'Saved',
    });
    await tick();
    expect(component.sending().size).toBe(0);
  });

  it('bounds automatic status checks, marks them background, and permits an explicit later check', async () => {
    const component = await setup();
    vi.useFakeTimers();
    void component.checkProcessing();
    http
      .expectOne('/api/ai-support/pages/11/processing')
      .flush(processingResponse(11, { processing: true, requestId: 'old' }));
    await tick();
    for (let index = 0; index < 20; index++) {
      vi.advanceTimersByTime(3000);
      await tick();
      const request = http.expectOne('/api/ai-support/pages/11/processing');
      expect(request.request.context.get(BACKGROUND_AUTH_REQUEST)).toBe(true);
      request.flush(
        processingResponse(11, {
          processing: true,
          requestId: 'old',
          elapsedSeconds: (index + 1) * 3,
        }),
      );
      await tick();
    }
    vi.advanceTimersByTime(30000);
    await tick();
    http.expectNone('/api/ai-support/pages/11/processing');
    void component.checkProcessing();
    const explicit = http.expectOne('/api/ai-support/pages/11/processing');
    expect(explicit.request.context.get(BACKGROUND_AUTH_REQUEST)).toBe(false);
    explicit.flush(processingResponse(11, { processing: true, requestId: 'old' }));
    await tick();
    TestBed.inject(AuthBoundaryService).reset();
    vi.advanceTimersByTime(3000);
    await tick();
    http.expectNone('/api/ai-support/pages/11/processing');
    expect(component.processing()).toBeNull();
  });

  it('uses a fresh retry ID after reloading a recovered revision and fences any older local HTTP', async () => {
    const component = await setup([message()]);
    component.setDraft('Original question');
    void component.send();
    const old = http.expectOne('/api/ai-support/chat');
    void component.load();
    http
      .expectOne('/api/ai-help/pages')
      .flush({ pages: [{ ...first, revision: 1 }, second], lastSelectedPageId: 11 });
    await tick();
    http
      .expectOne('/api/ai-help/pages/11/messages?page=0&size=50')
      .flush(windowResponse(11, [message()], false, 1));
    await tick();
    http
      .expectOne('/api/ai-support/pages/11/processing')
      .flush(processingResponse(11, { revision: 1 }));
    await tick();
    expect(component.sending().size).toBe(0);
    expect(component.draft()).toBe('');
    component.setDraft('Original question');
    void component.send();
    const fresh = http.expectOne('/api/ai-support/chat');
    expect(fresh.request.body.clientMessageId).not.toBe(old.request.body.clientMessageId);
    expect(fresh.request.body.revision).toBe(1);
    old.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 3, 'Old'),
      assistantStatus: 'COMPLETED',
      acknowledgment: 'Old',
    });
    await tick();
    expect(component.sending().has(11)).toBe(true);
    fresh.flush({
      pageId: 11,
      revision: 1,
      message: message(11, 4, 'Original question'),
      assistantStatus: 'COMPLETED',
      acknowledgment: 'Saved',
    });
    await tick();
    expect(component.sending().size).toBe(0);
  });

  it('refreshes a completed server request without automatically sending the retained draft', async () => {
    const component = await setup([message()], 11, false, { processing: true, requestId: 'old' });
    component.setDraft('Keep this until I choose Send');
    void component.checkProcessing();
    http.expectOne('/api/ai-support/pages/11/processing').flush(processingResponse());
    await tick();
    http
      .expectOne('/api/ai-help/pages/11/messages?page=0&size=50')
      .flush(
        windowResponse(11, [
          message(),
          { ...message(11, 2, 'Actual completed reply'), senderRole: 'ASSISTANT' },
        ]),
      );
    await tick();
    expect(component.serverBusy()).toBe(false);
    expect(component.messages().at(-1)?.content).toBe('Actual completed reply');
    expect(component.draft()).toBe('Keep this until I choose Send');
    http.expectNone('/api/ai-support/chat');
  });

  it('initializes a server-named default only if no chats exist and plus creates an independent page', async () => {
    fixture = TestBed.createComponent(AiHelpComponent);
    fixture.detectChanges();
    http.expectOne('/api/ai-help/pages').flush({ pages: [], lastSelectedPageId: null });
    await tick();
    const create = http.expectOne('/api/ai-help/pages');
    expect(create.request.method).toBe('POST');
    create.flush(first);
    await tick();
    http.expectOne('/api/ai-help/pages/11/messages?page=0&size=50').flush(windowResponse(11));
    await tick();
    http.expectOne('/api/ai-support/pages/11/processing').flush(processingResponse());
    await tick();
    void fixture.componentInstance.create();
    http.expectOne('/api/ai-help/pages').flush(second);
    await tick();
    http.expectOne('/api/ai-help/pages/22/messages?page=0&size=50').flush(windowResponse(22));
    await tick();
    http.expectOne('/api/ai-support/pages/22/processing').flush(processingResponse(22));
    await tick();
    expect(fixture.componentInstance.pages().map((page) => page.name)).toEqual([
      'Chat 1',
      'Chat 2',
    ]);
    expect(fixture.componentInstance.selectedId()).toBe(22);
  });

  it('sends JSON to verified support chat with selected ID and revision, and renders the persisted answer and sources', async () => {
    const component = await setup();
    component.setDraft('   ');
    await component.send();
    http.expectNone((request) => request.url.endsWith('/chat'));
    component.setDraft('hi');
    void component.send();
    void component.send();
    const request = http.expectOne('/api/ai-support/chat');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({
      pageId: 11,
      revision: 0,
      message: 'hi',
      clientMessageId: expect.stringMatching(/^[0-9a-f-]{36}$/),
    });
    expect(request.request.detectContentTypeHeader()).toBe('application/json');
    expect(request.request.params.keys()).toEqual([]);
    http.expectNone((item) => item.url === '/api/ai-help/chat');
    expect(component.draft()).toBe('');
    fixture.detectChanges();
    expect(component.messages().map((item) => item.content)).toEqual(['hi']);
    const spinner = fixture.nativeElement.querySelector('.pending-spinner') as HTMLElement;
    expect(spinner.parentElement?.textContent).toContain('You');
    expect(fixture.nativeElement.querySelectorAll('.pending-spinner')).toHaveLength(1);
    expect(fixture.nativeElement.querySelector('.send-chat').disabled).toBe(true);
    expect(fixture.nativeElement.querySelector('[role="dialog"]')).toBeNull();
    request.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'hi'),
      assistantMessage: { ...message(11, 2, 'A grounded answer.'), senderRole: 'ASSISTANT' },
      acknowledgment: 'Answer saved.',
      assistantStatus: 'COMPLETED',
      sources: [{ bookId: 7, title: 'Physics', page: 3, excerpt: 'The retrieved passage.' }],
    });
    await tick();
    expect(component.draft()).toBe('');
    expect(component.messages().map((item) => item.content)).toEqual(['hi', 'A grounded answer.']);
    expect(component.totalMessages()).toBe(2);
    expect(component.notice()).toBe('Answer saved.');
    expect(fixture.nativeElement.querySelectorAll('.chat-message')).toHaveLength(2);
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    expect(fixture.nativeElement.textContent).toContain('Physics');
    expect(fixture.nativeElement.textContent).toContain('The retrieved passage.');
    expect(fixture.nativeElement.textContent).not.toContain('AI generation is not connected');
  });

  it('retains failed text and the retry key, and does not erase a newer draft when an earlier send succeeds', async () => {
    const component = await setup();
    component.setDraft('first');
    void component.send();
    const failed = http.expectOne('/api/ai-support/chat');
    const requestId = failed.request.body.clientMessageId;
    failed.flush({ detail: 'Try again safely.' }, { status: 503, statusText: 'Unavailable' });
    await tick();
    expect(component.draft()).toBe('');
    expect(component.messages().map((item) => item.content)).toEqual(['first']);
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    component.setDraft('first');
    expect(component.error()).toBe('Try again safely.');
    void component.send();
    const retry = http.expectOne('/api/ai-support/chat');
    expect(retry.request.body.clientMessageId).toBe(requestId);
    component.setDraft('a newer draft');
    retry.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'first'),
      acknowledgment: 'Saved.',
      assistantStatus: 'COMPLETED',
    });
    await tick();
    expect(component.draft()).toBe('a newer draft');
    expect(component.messages()[0].content).toBe('first');
    expect(component.messages()).toHaveLength(1);
  });

  it('asks for missing information and reports a saved failed operation without claiming success', async () => {
    const component = await setup();
    component.setDraft('Rename a book');
    void component.send();
    http.expectOne('/api/ai-support/chat').flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'Rename a book'),
      assistantMessage: { ...message(11, 2, 'Which book and new name?'), senderRole: 'ASSISTANT' },
      acknowledgment: 'More information is needed.',
      assistantStatus: 'NEEDS_INPUT',
    });
    await tick();
    expect(component.messages().at(-1)?.content).toBe('Which book and new name?');
    expect(component.pendingTool()).toBeNull();
    http.expectNone((request) => request.url.endsWith('/chat'));
    component.setDraft('Rename book 7 to Physics');
    void component.send();
    http.expectOne('/api/ai-support/chat').flush({
      pageId: 11,
      revision: 0,
      message: message(11, 3, 'Rename book 7 to Physics'),
      assistantMessage: null,
      acknowledgment: 'The file is locked. No changes were made.',
      assistantStatus: 'FAILED',
      tools: [{ name: 'renameBook', status: 'FAILED', summary: 'The file is locked.' }],
    });
    await tick();
    expect(component.draft()).toBe('');
    expect(component.error()).toBe('The file is locked. No changes were made.');
    expect(component.notice()).toBe('');
    expect(component.messages()).toHaveLength(3);
    expect(fixture.nativeElement.querySelector('[role="alert"]').textContent).toContain(
      'No changes were made',
    );
    expect(fixture.nativeElement.textContent).toContain('The file is locked. (FAILED)');
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    component.setDraft('A next valid draft');
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('.send-chat').disabled).toBe(false);
  });

  it('retains the message on unauthorized support access and does not invent a reply', async () => {
    const component = await setup();
    component.setDraft('List another tenant files');
    void component.send();
    http
      .expectOne('/api/ai-support/chat')
      .flush(
        { detail: 'You cannot access these files.' },
        { status: 403, statusText: 'Forbidden' },
      );
    await tick();
    expect(component.draft()).toBe('');
    expect(component.messages().map((item) => item.content)).toEqual(['List another tenant files']);
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    expect(component.error()).toBe('You cannot access these files.');
    expect(component.sending().size).toBe(0);
  });

  it('never executes a proposed change until review and confirmation, and Cancel sends no request', async () => {
    const component = await setup();
    await prepareAction(component);
    component.askTool();
    fixture.detectChanges();
    const dialog: HTMLElement = fixture.nativeElement.querySelector('[role="dialog"]');
    expect(dialog.textContent).toContain('Permanently delete upload 7');
    expect(dialog.textContent).toContain('Review complete action details');
    expect(document.activeElement?.textContent?.trim()).toBe('Cancel');
    component.cancel();
    expect(component.confirmation()).toBeNull();
    expect(component.pendingTool()).toBeNull();
    http.expectNone('/api/ai-support/chat');
  });

  it('requires the exact typed destructive phrase and closes the review while the confirmed action waits', async () => {
    const component = await setup();
    const requiredPhrase = 'DELETE TENANT demo-8';
    component.setDraft('Delete tenant demo-8');
    void component.send();
    http.expectOne('/api/ai-support/chat').flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'Delete tenant demo-8'),
      assistantMessage: {
        ...message(11, 2, 'This deactivates all 3 users.'),
        senderRole: 'ASSISTANT',
      },
      acknowledgment: 'Review required.',
      assistantStatus: 'CONFIRMATION_REQUIRED',
      confirmation: {
        token: 'bound-tenant-token',
        tool: 'softDeleteManagedUser',
        arguments: { tenantId: 'demo-8' },
        requiredPhrase,
        summary: 'This deactivates all 3 users.',
      },
    });
    await tick();
    component.askTool();
    fixture.detectChanges();
    const input = fixture.nativeElement.querySelector(
      '#tool-confirmation-text',
    ) as HTMLInputElement;
    expect(input.value).toBe('');
    expect(fixture.nativeElement.querySelector('.confirm-action').disabled).toBe(true);
    component.confirmationText.set(requiredPhrase + ' ');
    await component.confirm();
    http.expectNone('/api/ai-support/chat');
    component.confirmationText.set(requiredPhrase);
    void component.confirm();
    const request = http.expectOne('/api/ai-support/chat');
    expect(request.request.body.action.confirmationText).toBe(requiredPhrase);
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[role="dialog"]')).toBeNull();
    expect(fixture.nativeElement.querySelectorAll('.pending-spinner')).toHaveLength(1);
    request.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 3, 'Delete tenant demo-8'),
      acknowledgment: 'Completed.',
      assistantStatus: 'COMPLETED',
    });
    await tick();
    expect(component.confirmationText()).toBe('');
  });

  it('reuses the reviewed action retry ID after explicit review and preserves a separate draft', async () => {
    const component = await setup();
    const originalId = await prepareAction(component);
    component.setDraft('A separate question');
    component.askTool();
    void component.confirm();
    void component.confirm();
    const failed = http.expectOne('/api/ai-support/chat');
    const confirmedId = failed.request.body.clientMessageId;
    expect(confirmedId).not.toBe(originalId);
    expect(failed.request.body.action).toEqual({
      tool: 'deleteUploadedFile',
      arguments: { uploadId: 7 },
      confirmationToken: 'server-bound-confirmation',
    });
    failed.flush({ detail: 'Try again safely.' }, { status: 503, statusText: 'Unavailable' });
    await tick();
    expect(component.confirmation()).toBeNull();
    expect(component.error()).toBe('Try again safely.');
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
    component.askTool();
    void component.confirm();
    const retry = http.expectOne('/api/ai-support/chat');
    expect(retry.request.body.clientMessageId).toBe(confirmedId);
    retry.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 3, 'Delete upload 7'),
      assistantMessage: { ...message(11, 4, 'Upload 7 was deleted.'), senderRole: 'ASSISTANT' },
      acknowledgment: 'Action completed.',
      assistantStatus: 'COMPLETED',
    });
    await tick();
    expect(component.pendingTool()).toBeNull();
    expect(component.draft()).toBe('A separate question');
    expect(component.messages()).toHaveLength(4);
    expect(component.messages().at(-1)?.content).toBe('Upload 7 was deleted.');
  });

  it('keeps confirmations scoped to their chat and clears them on a new message or logout', async () => {
    const component = await setup();
    await prepareAction(component);
    await switchTo(second);
    expect(component.pendingTool()).toBeNull();
    await switchTo(first);
    expect(component.pendingTool()?.pageId).toBe(11);
    component.setDraft('Please cancel that and search Physics');
    void component.send();
    expect(component.pendingTool()).toBeNull();
    const request = http.expectOne('/api/ai-support/chat');
    expect(request.request.body.action).toBeUndefined();
    TestBed.inject(AuthBoundaryService).reset();
    await tick();
    expect(request.cancelled).toBe(true);
    expect(component.pendingTool()).toBeNull();
    expect(component.confirmation()).toBeNull();
  });

  it('supports Enter to send and Shift+Enter to retain multiline composition', async () => {
    const component = await setup();
    component.setDraft('line one\nline two');
    const composition = new KeyboardEvent('keydown', {
      key: 'Enter',
      isComposing: true,
      cancelable: true,
    });
    component.composerKey(composition);
    expect(composition.defaultPrevented).toBe(false);
    const shift = new KeyboardEvent('keydown', { key: 'Enter', shiftKey: true, cancelable: true });
    component.composerKey(shift);
    expect(shift.defaultPrevented).toBe(false);
    http.expectNone('/api/ai-support/chat');
    const enter = new KeyboardEvent('keydown', { key: 'Enter', cancelable: true });
    component.composerKey(enter);
    expect(enter.defaultPrevented).toBe(true);
    http.expectOne('/api/ai-support/chat').flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'line one\nline two'),
      acknowledgment: 'Saved.',
      assistantStatus: 'COMPLETED',
    });
    await tick();
  });
  it('downloads an actual tool artifact as a blob with a safe server filename and keeps failures separate from the answer', async () => {
    const component = await setup();
    component.setDraft('Download book 7');
    void component.send();
    const artifact = {
      name: 'Suggested book.pdf',
      url: '/api/download/book-download?bookId=7',
      mediaType: 'application/pdf',
    };
    http.expectOne('/api/ai-support/chat').flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'Download book 7'),
      assistantMessage: {
        ...message(11, 2, 'Your authorized book download is ready.'),
        senderRole: 'ASSISTANT',
      },
      acknowledgment: 'Answer saved.',
      assistantStatus: 'COMPLETED',
      artifacts: [artifact],
    });
    await tick();
    vi.stubGlobal(
      'URL',
      class extends URL {
        static override createObjectURL = vi.fn(() => 'blob:artifact');
        static override revokeObjectURL = vi.fn();
      },
    );
    let filename = '';
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      filename = this.download;
    });
    void component.downloadArtifact(artifact);
    void component.downloadArtifact(artifact);
    const download = http.expectOne('/api/download/book-download?bookId=7');
    expect(download.request.responseType).toBe('blob');
    download.flush(new Blob(['%PDF-real-content'], { type: 'application/pdf' }), {
      headers: { 'Content-Disposition': 'attachment; filename="../Actual book.pdf"' },
    });
    await tick();
    expect(filename).toBe('Actual book.pdf');
    expect(component.downloadingArtifacts().size).toBe(0);
    expect(component.artifactError()).toBe('');
    void component.downloadArtifact(artifact);
    http.expectOne('/api/download/book-download?bookId=7').flush(
      new Blob([JSON.stringify({ detail: 'This download is no longer available.' })], {
        type: 'application/json',
      }),
      { status: 404, statusText: 'Not Found' },
    );
    await tick();
    await tick();
    expect(component.artifactError()).toBe('This download is no longer available.');
    expect(component.error()).toBe('');
    expect(component.notice()).toBe('Answer saved.');
    expect(component.messages()).toHaveLength(2);
    expect(URL.createObjectURL).toHaveBeenCalledTimes(1);
  });

  it('keeps a late send and an older-page response out of the newly selected chat', async () => {
    const component = await setup([message()], 11, true);
    component.setDraft('late first chat');
    void component.send();
    const pending = http.expectOne('/api/ai-support/chat');
    void component.loadOlder();
    const older = http.expectOne('/api/ai-help/pages/11/messages?page=1&size=50');
    await switchTo(second, [message(22, 3, 'second only')]);
    pending.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 2, 'late first chat'),
      acknowledgment: 'Saved.',
      assistantStatus: 'COMPLETED',
    });
    older.flush(windowResponse(11, [message(11, 4, 'old first chat')]));
    await tick();
    expect(component.messages().map((item) => item.content)).toEqual(['second only']);
    expect(component.loadingOlder()).toBe(false);
    expect(component.selectedId()).toBe(22);
  });

  it('loads older records for only the selected page and renames using its stable ID', async () => {
    const component = await setup([message(11, 9, 'newer')], 11, true);
    void component.loadOlder();
    http
      .expectOne('/api/ai-help/pages/11/messages?page=1&size=50')
      .flush(windowResponse(11, [message(11, 2, 'older')]));
    await tick();
    expect(component.messages().map((item) => item.content)).toEqual(['older', 'newer']);
    component.beginRename();
    component.renameText = 'नया नाम / Report';
    void component.rename();
    const rename = http.expectOne('/api/ai-help/pages/11');
    expect(rename.request.method).toBe('PATCH');
    expect(rename.request.body).toEqual({ name: 'नया नाम / Report' });
    rename.flush({ ...first, name: 'नया नाम / Report' });
    await tick();
    expect(component.selectedId()).toBe(11);
    expect(component.selected()?.name).toBe('नया नाम / Report');
    expect(component.messages()).toHaveLength(2);
  });

  it('edits another page inline, retains a failed name draft, and saves without changing selected messages or IDs', async () => {
    const component = await setup([message()]);
    const pencil = fixture.nativeElement.querySelector(
      '[aria-label="Rename Chat 2, chat 22"]',
    ) as HTMLButtonElement;
    expect(pencil.querySelector('svg')).not.toBeNull();
    pencil.click();
    await tick();
    expect(fixture.nativeElement.querySelector('[role="dialog"]')).toBeNull();
    const input = fixture.nativeElement.querySelector('#chat-page-name-22') as HTMLInputElement;
    expect(input.maxLength).toBe(150);
    input.value = '  Quarterly notes  ';
    input.dispatchEvent(new Event('input'));
    await tick();
    const save = fixture.nativeElement.querySelector(
      '[aria-label="Save name for chat 22"]',
    ) as HTMLButtonElement;
    save.click();
    const failed = http.expectOne('/api/ai-help/pages/22');
    expect(failed.request.method).toBe('PATCH');
    expect(failed.request.body).toEqual({ name: 'Quarterly notes' });
    failed.flush(
      { detail: 'The name could not be saved.' },
      { status: 503, statusText: 'Unavailable' },
    );
    await tick();
    expect(input.value).toBe('  Quarterly notes  ');
    expect(component.editingPageId()).toBe(22);
    expect(fixture.nativeElement.querySelector('#chat-name-error-22').textContent).toContain(
      'could not be saved',
    );
    expect(component.selectedId()).toBe(11);
    expect(component.messages().map((item) => item.messageId)).toEqual([1]);
    save.click();
    http.expectOne('/api/ai-help/pages/22').flush({ ...second, name: 'Quarterly notes' });
    await tick();
    expect(component.editingPageId()).toBeNull();
    expect(component.pages().map((page) => page.pageId)).toEqual([11, 22]);
    expect(
      fixture.nativeElement.querySelector('[aria-label="Open chat: Quarterly notes"]').textContent,
    ).toContain('ID 22');
    expect(component.selectedId()).toBe(11);
    expect(component.messages().map((item) => item.content)).toEqual(['Saved context']);
  });

  it('validates blank and overlong inline names before contacting the existing rename API', async () => {
    const component = await setup([message()]);
    component.beginRename(first);
    component.renameText = '   ';
    await component.rename();
    fixture.detectChanges();
    expect(component.renameError()).toContain('1 to 150');
    expect(fixture.nativeElement.querySelector('.save-chat-name').disabled).toBe(true);
    component.renameText = 'a'.repeat(151);
    await component.rename();
    expect(component.renameText).toHaveLength(151);
    expect(component.editingPageId()).toBe(11);
    http.expectNone((request) => request.method === 'PATCH');
  });

  it('restores a saved renamed page from the server with its original ID and conversation', async () => {
    const component = await setup([message()]);
    component.beginRename(first);
    component.renameText = 'Research notes';
    void component.rename();
    http.expectOne('/api/ai-help/pages/11').flush({ ...first, name: 'Research notes' });
    await tick();
    void component.load();
    http
      .expectOne('/api/ai-help/pages')
      .flush({ pages: [{ ...first, name: 'Research notes' }, second], lastSelectedPageId: 11 });
    await tick();
    http
      .expectOne('/api/ai-help/pages/11/messages?page=0&size=50')
      .flush(windowResponse(11, [message()]));
    await tick();
    http.expectOne('/api/ai-support/pages/11/processing').flush(processingResponse());
    await tick();
    expect(component.selected()?.name).toBe('Research notes');
    expect(component.selectedId()).toBe(11);
    expect(component.messages().map((item) => item.content)).toEqual(['Saved context']);
    expect(
      fixture.nativeElement.querySelector('[aria-label="Open chat: Research notes"]').textContent,
    ).toContain('ID 11');
  });

  it('reconciles a persisted USER record with its pending bubble and keeps one copy after the response', async () => {
    const component = await setup();
    component.setDraft('One submitted message');
    void component.send();
    const pending = http.expectOne('/api/ai-support/chat');
    void component.load();
    http.expectOne('/api/ai-help/pages').flush({ pages: [first, second], lastSelectedPageId: 11 });
    await tick();
    http
      .expectOne('/api/ai-help/pages/11/messages?page=0&size=50')
      .flush(windowResponse(11, [message(11, 1, 'One submitted message')]));
    await tick();
    http.expectOne('/api/ai-support/pages/11/processing').flush(
      processingResponse(11, {
        processing: true,
        requestId: pending.request.body.clientMessageId,
      }),
    );
    await tick();
    expect(component.messages()).toHaveLength(1);
    expect(fixture.nativeElement.querySelectorAll('.pending-spinner')).toHaveLength(1);
    pending.flush({
      pageId: 11,
      revision: 0,
      message: message(11, 1, 'One submitted message'),
      assistantMessage: { ...message(11, 2, 'Saved answer'), senderRole: 'ASSISTANT' },
      acknowledgment: 'Saved.',
      assistantStatus: 'COMPLETED',
    });
    await tick();
    expect(component.messages().map((item) => item.content)).toEqual([
      'One submitted message',
      'Saved answer',
    ]);
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
  });

  it('reconciles a pending bubble when a recovered older reply shifts its persisted message order', async () => {
    const component = await setup();
    component.setDraft('An earlier question');
    void component.send();
    http
      .expectOne('/api/ai-support/chat')
      .flush(
        { detail: 'The connection was interrupted.' },
        { status: 503, statusText: 'Unavailable' },
      );
    await tick();
    component.setDraft('A different pending question');
    void component.send();
    const pending = http.expectOne('/api/ai-support/chat');
    expect(component.messages().at(-1)?.messageOrder).toBe(2);
    void component.load();
    http.expectOne('/api/ai-help/pages').flush({ pages: [first, second], lastSelectedPageId: 11 });
    await tick();
    const persisted = [
      message(11, 1, 'An earlier question'),
      { ...message(11, 2, 'The earlier saved reply'), senderRole: 'ASSISTANT' as const },
      message(11, 3, 'A different pending question'),
    ];
    http
      .expectOne('/api/ai-help/pages/11/messages?page=0&size=50')
      .flush(windowResponse(11, persisted));
    await tick();
    http
      .expectOne('/api/ai-support/pages/11/processing')
      .flush(
        processingResponse(11, {
          processing: true,
          requestId: pending.request.body.clientMessageId,
        }),
      );
    await tick();
    expect(component.messages().map((item) => item.messageId)).toEqual([1, 2, 3]);
    const spinner = fixture.nativeElement.querySelector('.pending-spinner') as HTMLElement;
    expect(fixture.nativeElement.querySelectorAll('.pending-spinner')).toHaveLength(1);
    expect(spinner.closest('.chat-message')?.textContent).toContain('A different pending question');
    expect(spinner.parentElement?.textContent).toContain('You');
    expect(component.messages().find((item) => item.messageId === 3)?.pending).toBe(true);
    pending.flush({
      pageId: 11,
      revision: 0,
      message: persisted[2],
      assistantMessage: { ...message(11, 4, 'The new saved reply'), senderRole: 'ASSISTANT' },
      acknowledgment: 'Saved.',
      assistantStatus: 'COMPLETED',
    });
    await tick();
    expect(component.messages().map((item) => item.messageId)).toEqual([1, 2, 3, 4]);
    expect(fixture.nativeElement.querySelector('.pending-spinner')).toBeNull();
  });

  it('requires separate confirmation for Clean, offers download first, and retains the page/name after success', async () => {
    const component = await setup([message()]);
    component.ask('clean');
    fixture.detectChanges();
    http.expectNone((request) => request.method === 'DELETE');
    expect(fixture.nativeElement.querySelector('[role="dialog"]').textContent).toContain(
      'cannot subsequently be downloaded',
    );
    expect(fixture.nativeElement.querySelector('[role="dialog"]').textContent).toContain(
      'Download PDF first',
    );
    component.cancel();
    http.expectNone((request) => request.method === 'DELETE');
    expect(component.messages()).toHaveLength(1);
    component.ask('clean');
    void component.confirm();
    const clean = http.expectOne('/api/ai-help/pages/11/messages?revision=0');
    expect(clean.request.method).toBe('DELETE');
    expect(component.messages()).toHaveLength(1);
    clean.flush({ ...first, revision: 1 });
    await tick();
    expect(component.messages()).toEqual([]);
    expect(component.selected()?.name).toBe('Chat 1');
    expect(component.selected()?.revision).toBe(1);
    expect(component.pages()).toHaveLength(2);
    component.setDraft('after clean');
    void component.send();
    http.expectOne('/api/ai-support/chat').flush({
      pageId: 11,
      revision: 1,
      message: message(11, 2, 'after clean'),
      acknowledgment: 'Saved.',
      assistantStatus: 'COMPLETED',
    });
    await tick();
  });

  it('retains conversation on failed cleanup and only deletes one confirmed page after backend success', async () => {
    const component = await setup([message()]);
    component.ask('delete');
    void component.confirm();
    http
      .expectOne('/api/ai-help/pages/11?revision=0')
      .flush({ detail: 'Database unavailable.' }, { status: 503, statusText: 'Unavailable' });
    await tick();
    expect(component.pages()).toHaveLength(2);
    expect(component.messages()).toHaveLength(1);
    expect(component.confirmation()?.kind).toBe('delete');
    expect(component.error()).toBe('Database unavailable.');
    void component.confirm();
    http.expectOne('/api/ai-help/pages/11?revision=0').flush({ lastSelectedPageId: 22 });
    await tick();
    http.expectOne('/api/ai-help/pages/22/messages?page=0&size=50').flush(windowResponse(22));
    await tick();
    http.expectOne('/api/ai-support/pages/22/processing').flush(processingResponse(22));
    await tick();
    expect(component.pages().map((page) => page.pageId)).toEqual([22]);
    expect(component.selectedId()).toBe(22);
    http.expectNone((request) => request.url.endsWith('/selection'));
  });

  it('requests a full selected-chat PDF by ID and keeps its current server filename when switching pages during export', async () => {
    const component = await setup([message()]);
    vi.stubGlobal(
      'URL',
      class extends URL {
        static override createObjectURL = vi.fn(() => 'blob:chat');
        static override revokeObjectURL = vi.fn();
      },
    );
    let saved = '';
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      saved = this.download;
    });
    void component.download();
    const pdf = http.expectOne('/api/ai-help/pages/11/pdf');
    expect(pdf.request.responseType).toBe('blob');
    expect(pdf.request.params.keys()).toEqual([]);
    await switchTo(second);
    pdf.flush(new Blob(['%PDF-full-conversation'], { type: 'application/pdf' }), {
      headers: {
        'Content-Disposition': "attachment; filename*=UTF-8''%E0%A4%A8%E0%A4%BE%E0%A4%AE.pdf",
      },
    });
    await tick();
    expect(saved).toBe('नाम.pdf');
    expect(component.selectedId()).toBe(22);
    expect(component.notice()).not.toContain('Download ready');
  });

  it('clears account state and cancels in-flight requests on logout without cleaning/deleting stored chats', async () => {
    const component = await setup([message()]);
    component.setDraft('private draft');
    void component.send();
    const request = http.expectOne('/api/ai-support/chat');
    TestBed.inject(AuthBoundaryService).reset();
    await tick();
    expect(request.cancelled).toBe(true);
    expect(component.pages()).toEqual([]);
    expect(component.messages()).toEqual([]);
    expect(component.draft()).toBe('');
    http.expectNone((item) => item.method === 'DELETE');
  });

  it('opens a new server-named default after deleting the final page without reusing the deleted ID', async () => {
    fixture = TestBed.createComponent(AiHelpComponent);
    fixture.detectChanges();
    http.expectOne('/api/ai-help/pages').flush({ pages: [first], lastSelectedPageId: 11 });
    await tick();
    http
      .expectOne('/api/ai-help/pages/11/messages?page=0&size=50')
      .flush(windowResponse(11, [message()]));
    await tick();
    http.expectOne('/api/ai-support/pages/11/processing').flush(processingResponse());
    await tick();
    const component = fixture.componentInstance;
    component.ask('delete');
    void component.confirm();
    http.expectOne('/api/ai-help/pages/11?revision=0').flush({ lastSelectedPageId: null });
    await tick();
    const newPage = { ...first, pageId: 33, name: 'Chat 3' };
    http.expectOne('/api/ai-help/pages').flush(newPage);
    await tick();
    http.expectOne('/api/ai-help/pages/33/messages?page=0&size=50').flush(windowResponse(33));
    await tick();
    http.expectOne('/api/ai-support/pages/33/processing').flush(processingResponse(33));
    await tick();
    expect(component.selected()?.pageId).toBe(33);
    expect(component.selected()?.name).toBe('Chat 3');
    expect(component.messages()).toEqual([]);
    expect(component.pages()).toEqual([newPage]);
  });

  it('shows empty/export errors without downloading fabricated PDF data or changing the conversation', async () => {
    const component = await setup([message()]);
    vi.stubGlobal(
      'URL',
      class extends URL {
        static override createObjectURL = vi.fn(() => 'blob:chat');
        static override revokeObjectURL = vi.fn();
      },
    );
    void component.download();
    http.expectOne('/api/ai-help/pages/11/pdf').flush(
      new Blob([JSON.stringify({ detail: 'This chat has no messages to export.' })], {
        type: 'application/json',
      }),
      { status: 409, statusText: 'Conflict' },
    );
    await tick();
    await tick();
    expect(component.error()).toBe('This chat has no messages to export.');
    expect(URL.createObjectURL).not.toHaveBeenCalled();
    expect(component.messages()).toHaveLength(1);
  });

  it('restores saved messages again on a fresh open after logout without clean/delete side effects', async () => {
    await setup([message(11, 8, 'Previously saved private message')]);
    TestBed.inject(AuthBoundaryService).reset();
    await tick();
    fixture.destroy();
    await setup([message(11, 8, 'Previously saved private message')]);
    expect(fixture.componentInstance.messages()[0].content).toBe(
      'Previously saved private message',
    );
    http.expectNone((request) => request.method === 'DELETE');
  });
});
