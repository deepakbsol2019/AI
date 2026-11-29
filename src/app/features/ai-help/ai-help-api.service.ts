import { DOCUMENT } from '@angular/common';
import { HttpClient, HttpContext, HttpParams, HttpResponse } from '@angular/common/http';
import { inject, Injectable } from '@angular/core';
import { Observable, throwError } from 'rxjs';
import { API_CONFIG } from '../../core/configuration/api.config';
import { BACKGROUND_AUTH_REQUEST } from '../user/security/background-auth.context';

export interface ChatPage {
  pageId: number;
  name: string;
  description: string | null;
  createdAt: string;
  updatedAt: string;
  revision: number;
}
export interface ChatMessage {
  messageId: number;
  pageId: number;
  senderRole: 'USER' | 'ASSISTANT';
  content: string;
  createdAt: string;
  messageOrder: number;
}
export interface ChatPages {
  pages: ChatPage[];
  lastSelectedPageId: number | null;
}
export interface ChatMessages {
  pageId: number;
  revision: number;
  messages: ChatMessage[];
  number: number;
  size: number;
  totalElements: number;
  totalPages: number;
  hasOlder: boolean;
}
export interface ChatProcessingStatus {
  pageId: number;
  revision: number;
  processing: boolean;
  requestId: string | null;
  startedAt: string | null;
  elapsedSeconds: number;
  message: string;
}
export interface ChatRecovery {
  pageId: number;
  revision: number;
  recoveredRequestIds: string[];
  acknowledgment: string;
}
export interface ChatSubmission {
  pageId: number;
  message: ChatMessage;
  assistantMessage: ChatMessage | null;
  acknowledgment: string;
  assistantStatus: 'COMPLETED' | 'FAILED' | 'NEEDS_INPUT' | 'CONFIRMATION_REQUIRED';
  revision: number;
  confirmation?: ChatToolConfirmation | null;
  sources?: ChatSource[];
  tools?: ChatToolResult[];
  artifacts?: ChatArtifact[];
}
export interface ChatToolAction {
  tool: string;
  arguments: Record<string, unknown>;
  confirmationToken?: string;
  confirmationText?: string | null;
}
export interface ChatToolConfirmation {
  token: string;
  tool: string;
  arguments: Record<string, unknown>;
  summary: string;
  requiredPhrase?: string | null;
}
export interface ChatSource {
  bookId: number;
  topicId?: number;
  title: string;
  page?: number;
  excerpt?: string;
}
export interface ChatToolResult {
  name: string;
  status: string;
  summary?: string;
}
export interface ChatArtifact {
  name: string;
  url: string;
  mediaType: string;
}

@Injectable({ providedIn: 'root' })
export class AiHelpApiService {
  private readonly http = inject(HttpClient);
  private readonly document = inject(DOCUMENT);
  private readonly apiBase = inject(API_CONFIG).baseUrl.replace(/\/$/, '');
  private readonly base = `${this.apiBase}/ai-help`;

  list(): Observable<ChatPages> {
    return this.http.get<ChatPages>(`${this.base}/pages`);
  }
  create(): Observable<ChatPage> {
    return this.http.post<ChatPage>(`${this.base}/pages`, {});
  }
  select(pageId: number): Observable<ChatPage> {
    return this.http.put<ChatPage>(`${this.base}/selection`, { pageId });
  }
  rename(pageId: number, name: string): Observable<ChatPage> {
    return this.http.patch<ChatPage>(`${this.base}/pages/${pageId}`, { name });
  }
  messages(pageId: number, page = 0, background = false): Observable<ChatMessages> {
    return this.http.get<ChatMessages>(`${this.base}/pages/${pageId}/messages`, {
      params: new HttpParams().set('page', page).set('size', 50),
      context: new HttpContext().set(BACKGROUND_AUTH_REQUEST, background),
    });
  }
  send(
    pageId: number,
    revision: number,
    text: string,
    requestId: string,
    action?: ChatToolAction,
  ): Observable<ChatSubmission> {
    return this.http.post<ChatSubmission>(`${this.apiBase}/ai-support/chat`, {
      pageId,
      revision,
      message: text,
      clientMessageId: requestId,
      ...(action ? { action } : {}),
    });
  }
  processing(pageId: number, background = false): Observable<ChatProcessingStatus> {
    return this.http.get<ChatProcessingStatus>(
      `${this.apiBase}/ai-support/pages/${pageId}/processing`,
      {
        context: new HttpContext().set(BACKGROUND_AUTH_REQUEST, background),
      },
    );
  }
  recover(pageId: number, revision: number): Observable<ChatRecovery> {
    return this.http.post<ChatRecovery>(`${this.apiBase}/ai-support/pages/${pageId}/recover`, {
      revision,
    });
  }
  clean(pageId: number, revision: number): Observable<ChatPage> {
    return this.http.delete<ChatPage>(`${this.base}/pages/${pageId}/messages`, {
      params: new HttpParams().set('revision', revision),
    });
  }
  delete(pageId: number, revision: number): Observable<{ lastSelectedPageId: number | null }> {
    return this.http.delete<{ lastSelectedPageId: number | null }>(`${this.base}/pages/${pageId}`, {
      params: new HttpParams().set('revision', revision),
    });
  }
  pdf(pageId: number): Observable<HttpResponse<Blob>> {
    return this.http.get(`${this.base}/pages/${pageId}/pdf`, {
      responseType: 'blob',
      observe: 'response',
    });
  }
  artifact(artifact: ChatArtifact): Observable<HttpResponse<Blob>> {
    try {
      const base = new URL(`${this.apiBase}/`, this.document.baseURI);
      const url = new URL(artifact.url, base);
      if (
        (!artifact.url.startsWith('/') && !/^https?:\/\//i.test(artifact.url)) ||
        artifact.url.startsWith('//') ||
        !['http:', 'https:'].includes(url.protocol) ||
        url.origin !== base.origin ||
        !url.pathname.startsWith(base.pathname) ||
        url.username ||
        url.password
      )
        throw new Error('This download is outside the configured application API.');
      url.hash = '';
      const target =
        url.origin === new URL(this.document.baseURI).origin
          ? `${url.pathname}${url.search}`
          : url.href;
      return this.http.get(target, { responseType: 'blob', observe: 'response' });
    } catch (failure) {
      return throwError(() => failure);
    }
  }
}
