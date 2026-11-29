import { Component, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router, RouterOutlet } from '@angular/router';
import { AssistantComponent } from './assistant.component';
import { AssistantService } from './assistant.service';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { AuthSessionService } from '../user/services/auth-session.service';
import { AssistantWorkspaceService } from './assistant-workspace.service';

@Component({ selector: 'app-assistant-page-fixture', template: '<p>Application page</p>' })
class PageFixture {}
@Component({
  selector: 'app-assistant-shell-fixture',
  imports: [RouterOutlet, AssistantComponent],
  template: '<router-outlet/><app-global-assistant />',
})
class ShellFixture {}

describe('One global assistant launcher and panel', () => {
  let assistant: {
    capabilities: ReturnType<typeof signal<any>>;
    opened: ReturnType<typeof signal<boolean>>;
    minimized: ReturnType<typeof signal<boolean>>;
    busy: ReturnType<typeof signal<boolean>>;
    draft: ReturnType<typeof signal<string>>;
    run: ReturnType<typeof signal<any>>;
    messages: ReturnType<typeof signal<any[]>>;
    error: ReturnType<typeof signal<string>>;
    pageContext: ReturnType<typeof signal<any>>;
    activity: ReturnType<typeof signal<string>>;
    welcome: ReturnType<typeof signal<string>>;
    open: ReturnType<typeof vi.fn>;
    close: ReturnType<typeof vi.fn>;
    minimize: ReturnType<typeof vi.fn>;
    restore: ReturnType<typeof vi.fn>;
    canSend: ReturnType<typeof vi.fn>;
    submit: ReturnType<typeof vi.fn>;
    retry: ReturnType<typeof vi.fn>;
    cancelRun: ReturnType<typeof vi.fn>;
    choose: ReturnType<typeof vi.fn>;
  };
  beforeEach(() => {
    assistant = {
      capabilities: signal({ available: true, manage: false, actions: [] }),
      opened: signal(false),
      minimized: signal(false),
      busy: signal(false),
      draft: signal(''),
      run: signal(null),
      messages: signal([]),
      error: signal(''),
      pageContext: signal({ page: '/', pageTitle: 'Home', activeTab: 'PDF' }),
      activity: signal(''),
      welcome: signal('Ask to find or view a PDF book.'),
      open: vi.fn(() => {
        assistant.opened.set(true);
        assistant.minimized.set(false);
      }),
      close: vi.fn(() => assistant.opened.set(false)),
      minimize: vi.fn(() => assistant.minimized.set(true)),
      restore: vi.fn(() => assistant.minimized.set(false)),
      canSend: vi.fn(() => true),
      submit: vi.fn(),
      retry: vi.fn(),
      cancelRun: vi.fn(),
      choose: vi.fn(),
    };
    TestBed.configureTestingModule({
      imports: [ShellFixture],
      providers: [
        provideRouter([
          { path: '', component: PageFixture },
          { path: 'user/profile', component: PageFixture },
        ]),
        { provide: AssistantService, useValue: assistant },
      ],
    });
  });
  afterEach(() => {
    TestBed.resetTestingModule();
    document.querySelectorAll('.assistant-floating').forEach((node) => node.remove());
  });
  const launcher = () =>
    document.querySelector<HTMLButtonElement>('button[aria-label="Open AI assistant"]');
  it('hides for an ungranted user and retains exactly one shared instance across routes', async () => {
    const fixture = TestBed.createComponent(ShellFixture);
    fixture.detectChanges();
    await fixture.whenStable();
    const global = fixture.nativeElement.querySelector('app-global-assistant');
    expect(launcher()).not.toBeNull();
    expect(launcher()?.textContent?.trim()).toBe('AI');
    await TestBed.inject(Router).navigateByUrl('/user/profile');
    fixture.detectChanges();
    await fixture.whenStable();
    expect(fixture.nativeElement.querySelector('app-global-assistant')).toBe(global);
    expect(document.querySelectorAll('button[aria-label="Open AI assistant"]')).toHaveLength(1);
    assistant.capabilities.set({ available: false, manage: false, actions: [] });
    fixture.detectChanges();
    expect(launcher()).toBeNull();
  });
  it('opens, minimizes, restores and closes without cancelling an active run', async () => {
    const fixture = TestBed.createComponent(ShellFixture);
    fixture.detectChanges();
    await fixture.whenStable();
    launcher()!.click();
    fixture.detectChanges();
    expect(document.querySelector('.assistant-panel')).not.toBeNull();
    assistant.busy.set(true);
    fixture.detectChanges();
    document.querySelector<HTMLButtonElement>('[aria-label="Minimize assistant"]')!.click();
    fixture.detectChanges();
    expect(document.querySelector('textarea')).toBeNull();
    document.querySelector<HTMLButtonElement>('[aria-label="Restore assistant"]')!.click();
    fixture.detectChanges();
    expect(document.querySelector('textarea')).not.toBeNull();
    document.querySelector<HTMLButtonElement>('[aria-label="Close assistant"]')!.click();
    fixture.detectChanges();
    expect(document.querySelector('.assistant-panel')).toBeNull();
    expect(assistant.busy()).toBe(true);
    expect(assistant.cancelRun).not.toHaveBeenCalled();
  });
  it('moves the same launcher into native top-layer views and restores it when the view closes', async () => {
    const fixture = TestBed.createComponent(ShellFixture);
    fixture.detectChanges();
    await fixture.whenStable();
    const same = launcher();
    const dialog = document.createElement('dialog');
    document.body.appendChild(dialog);
    dialog.setAttribute('open', '');
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(dialog.querySelector('[aria-label="Open AI assistant"]')).toBe(same);
    expect(document.querySelectorAll('.assistant-floating')).toHaveLength(1);
    dialog.removeAttribute('open');
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(same?.closest('dialog')).toBeNull();
    dialog.remove();
  });
  it('submits panel input and reserves settings navigation for management access', async () => {
    assistant.opened.set(true);
    const fixture = TestBed.createComponent(ShellFixture);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(document.querySelector('[aria-label="Assistant settings"]')).toBeNull();
    const input = document.querySelector<HTMLTextAreaElement>('#assistant-request')!;
    input.value = 'Show XYZ';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
    document
      .querySelector('form.assistant-composer')!
      .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    expect(assistant.draft()).toBe('Show XYZ');
    expect(assistant.submit).toHaveBeenCalledOnce();
    assistant.capabilities.set({ available: true, manage: true, actions: [] });
    fixture.detectChanges();
    expect(
      document
        .querySelector<HTMLAnchorElement>('[aria-label="Assistant settings"]')
        ?.getAttribute('href'),
    ).toBe('/user/assistant');
  });
  it('shows page context, actual progress and matching choices as they arrive', async () => {
    assistant.opened.set(true);
    assistant.busy.set(true);
    assistant.pageContext.set({ page: '/', pageTitle: 'Home', activeTab: 'CSV / Excel' });
    assistant.run.set({
      status: 'RUNNING',
      steps: [],
      history: [],
      progress: [{ sequence: 1, code: 'SEARCHING', message: 'Searching accessible books.' }],
    });
    const fixture = TestBed.createComponent(ShellFixture);
    fixture.detectChanges();
    await fixture.whenStable();
    expect(document.querySelector('[aria-label="Current page context"]')?.textContent).toContain(
      'CSV / Excel',
    );
    expect(document.querySelector('[aria-label="Live action progress"]')?.textContent).toContain(
      'Searching accessible books.',
    );
    assistant.busy.set(false);
    assistant.run.set({
      ...assistant.run(),
      status: 'WAITING_USER',
      choices: [{ bookId: 22, bookName: 'Advanced Java' }],
      progress: [
        ...assistant.run().progress,
        { sequence: 2, code: 'RESULTS_FOUND', message: 'Found 2 matching books.' },
      ],
    });
    fixture.detectChanges();
    const choice = document.querySelector<HTMLButtonElement>('.assistant-choices button')!;
    expect(choice.textContent).toContain('Advanced Java');
    choice.click();
    expect(assistant.choose).toHaveBeenCalledExactlyOnceWith(22);
    expect(document.querySelector('[aria-label="Live action progress"]')?.textContent).toContain(
      'Found 2 matching books.',
    );
  });
});

describe('Authorized AI launcher click', () => {
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [AssistantComponent],
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: AuthSessionService, useValue: { user: signal({ userId: 7, tenantId: 3 }) } },
        {
          provide: AssistantWorkspaceService,
          useValue: { selectedBookId: signal(null), execute: vi.fn() },
        },
      ],
    });
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => {
    try {
      http.verify();
    } finally {
      TestBed.resetTestingModule();
      document.querySelectorAll('.assistant-floating').forEach((node) => node.remove());
    }
  });
  it('opens the chat box before its access refresh completes and respects a subsequent Close', async () => {
    const fixture = TestBed.createComponent(AssistantComponent);
    fixture.detectChanges();
    http
      .expectOne('/api/assistant/capabilities')
      .flush({ available: true, manage: false, actions: [] });
    for (let i = 0; i < 5; i++) await Promise.resolve();
    await fixture.whenStable();
    fixture.detectChanges();
    const launcher = document.querySelector<HTMLButtonElement>(
      'button[aria-label="Open AI assistant"]',
    )!;
    expect(launcher.textContent?.trim()).toBe('AI');
    const checking = fixture.componentInstance.assistant.refreshCapabilities(true);
    const refresh = http.expectOne('/api/assistant/capabilities');
    launcher.click();
    fixture.detectChanges();
    expect(document.querySelector('.assistant-panel')).not.toBeNull();
    expect(document.querySelector('#assistant-request')).not.toBeNull();
    expect(launcher.getAttribute('aria-expanded')).toBe('true');
    expect(document.querySelectorAll('button[aria-label="Open AI assistant"]')).toHaveLength(1);
    document.querySelector<HTMLButtonElement>('[aria-label="Close assistant"]')!.click();
    fixture.detectChanges();
    refresh.flush({ available: true, manage: false, actions: [] });
    await checking;
    await fixture.whenStable();
    fixture.detectChanges();
    expect(document.querySelector('.assistant-panel')).toBeNull();
    expect(launcher.getAttribute('aria-expanded')).toBe('false');
    http.expectNone('/api/assistant/runs');
  });
});
