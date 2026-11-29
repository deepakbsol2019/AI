import { provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { firstValueFrom } from 'rxjs';
import { API_CONFIG } from '../../core/configuration/api.config';
import { authInterceptor } from '../user/security/auth.interceptor';
import { BACKGROUND_AUTH_REQUEST } from '../user/security/background-auth.context';
import { AuthSessionService } from '../user/services/auth-session.service';
import { AiHelpApiService } from './ai-help-api.service';

describe('Support chat API integration', () => {
  let http: HttpTestingController;
  let api: AiHelpApiService;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(withInterceptors([authInterceptor])),
        provideHttpClientTesting(),
        { provide: API_CONFIG, useValue: { baseUrl: '/application/api/' } },
        {
          provide: AuthSessionService,
          useValue: {
            token: vi.fn(() => Promise.resolve('signed-in-token')),
            tokenForBackgroundRequest: vi.fn(() => 'background-token'),
            invalidate: vi.fn(),
          },
        },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    api = TestBed.inject(AiHelpApiService);
  });

  afterEach(() => http.verify());

  it('checks processing in the background without renewing an unattended session', async () => {
    const result = firstValueFrom(api.processing(11, true));
    const request = http.expectOne('/application/api/ai-support/pages/11/processing');
    expect(request.request.method).toBe('GET');
    expect(request.request.context.get(BACKGROUND_AUTH_REQUEST)).toBe(true);
    expect(request.request.headers.get('Authorization')).toBe('Bearer background-token');
    expect(TestBed.inject(AuthSessionService).token).not.toHaveBeenCalled();
    http.expectNone('/application/api/user/auth/csrf');
    request.flush({ pageId: 11, revision: 3, processing: true });
    expect((await result).processing).toBe(true);
  });

  it('recovers only the reviewed page and revision with authenticated CSRF transport', async () => {
    const result = firstValueFrom(api.recover(11, 3));
    await Promise.resolve();
    http
      .expectOne('/application/api/user/auth/csrf')
      .flush({ token: 'fresh-csrf', headerName: 'X-XSRF-TOKEN' });
    const request = http.expectOne('/application/api/ai-support/pages/11/recover');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({ revision: 3 });
    expect(request.request.headers.get('Authorization')).toBe('Bearer signed-in-token');
    expect(request.request.headers.get('X-XSRF-TOKEN')).toBe('fresh-csrf');
    request.flush({
      pageId: 11,
      revision: 4,
      recoveredRequestIds: ['old-request'],
      acknowledgment: 'No request was replayed.',
    });
    expect((await result).revision).toBe(4);
  });

  it('uses the configured support endpoint with bearer and fresh CSRF while preserving chat IDs and multiline text', async () => {
    const result = firstValueFrom(
      api.send(11, 3, 'First line\nSecond line', 'client-message-uuid'),
    );
    await Promise.resolve();
    http
      .expectOne('/application/api/user/auth/csrf')
      .flush({ token: 'fresh-csrf', headerName: 'X-XSRF-TOKEN' });
    const request = http.expectOne('/application/api/ai-support/chat');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({
      pageId: 11,
      revision: 3,
      message: 'First line\nSecond line',
      clientMessageId: 'client-message-uuid',
    });
    expect(request.request.headers.get('Authorization')).toBe('Bearer signed-in-token');
    expect(request.request.headers.get('X-XSRF-TOKEN')).toBe('fresh-csrf');
    expect(request.request.withCredentials).toBe(true);
    request.flush({ pageId: 11, assistantStatus: 'COMPLETED' });
    expect((await result).pageId).toBe(11);
    http.expectNone((item) => item.url.includes('/ai-help/chat'));
  });

  it('sends exactly the reviewed tool arguments and confirmation token', async () => {
    const action = {
      tool: 'deleteUploadedFile',
      arguments: { uploadId: 7 },
      confirmationToken: 'bound-token',
    };
    const result = firstValueFrom(api.send(11, 3, 'Delete upload 7', 'confirmation-uuid', action));
    await Promise.resolve();
    http
      .expectOne('/application/api/user/auth/csrf')
      .flush({ token: 'fresh-csrf', headerName: 'X-XSRF-TOKEN' });
    const request = http.expectOne('/application/api/ai-support/chat');
    expect(request.request.body.action).toEqual(action);
    expect(request.request.body.clientMessageId).toBe('confirmation-uuid');
    request.flush({ pageId: 11, assistantStatus: 'COMPLETED' });
    await result;
  });

  it('fetches an artifact through the protected client without navigating to a bearer URL', async () => {
    const result = firstValueFrom(
      api.artifact({
        name: 'book.pdf',
        url: '/application/api/download/book-download?bookId=7',
        mediaType: 'application/pdf',
      }),
    );
    await Promise.resolve();
    const request = http.expectOne('/application/api/download/book-download?bookId=7');
    expect(request.request.method).toBe('GET');
    expect(request.request.responseType).toBe('blob');
    expect(request.request.headers.get('Authorization')).toBe('Bearer signed-in-token');
    expect(request.request.withCredentials).toBe(true);
    http.expectNone('/application/api/user/auth/csrf');
    request.flush(new Blob(['%PDF-content'], { type: 'application/pdf' }));
    expect((await result).body?.size).toBeGreaterThan(0);
  });

  it('rejects external, protocol-relative, non-API and path-escape artifact URLs without requests', async () => {
    for (const url of [
      'https://example.com/application/api/download',
      '//example.com/application/api/download',
      '/application/api-other/download',
      '/application/api/../private',
      'javascript:alert(1)',
      'download/book-download?bookId=7',
    ]) {
      await expect(
        firstValueFrom(api.artifact({ name: 'book.pdf', url, mediaType: 'application/pdf' })),
      ).rejects.toThrow();
    }
    http.expectNone(() => true);
  });
});
