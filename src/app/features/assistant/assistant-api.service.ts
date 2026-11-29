import { HttpClient, HttpContext } from '@angular/common/http';
import { inject, Injectable } from '@angular/core';
import { API_CONFIG } from '../../core/configuration/api.config';
import { BACKGROUND_AUTH_REQUEST } from '../user/security/background-auth.context';
import type { Book } from '../books/models/book.models';

export type RunStatus =
  'PENDING' | 'RUNNING' | 'WAITING_USER' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
export interface AssistantAction {
  actionKey: string;
  version: number;
  executor: 'FRONTEND' | 'BACKEND';
  description: string;
}
export interface AssistantCapabilities {
  available: boolean;
  manage: boolean;
  actions: AssistantAction[];
}
export interface AssistantStep {
  id: number;
  stepNo: number;
  actionKey: string;
  actionVersion: number;
  executor: 'FRONTEND' | 'BACKEND';
  arguments: Record<string, unknown>;
  status: 'PENDING' | 'DISPATCHED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
}
export interface AssistantBook {
  bookId: number;
  bookName: string;
}
export interface AssistantPageContext {
  page: string;
  pageTitle: string;
  activeTab?: string;
  selectedBookId?: number;
}
export interface AssistantProgress {
  sequence: number;
  code: string;
  message: string;
}
export interface AssistantRun {
  id: number;
  requestKey: string;
  status: RunStatus;
  message: string;
  steps: AssistantStep[];
  history: {
    stepId: number;
    actionOrder: number;
    actionLabel: string;
    actionInput: Record<string, unknown> | null;
  }[];
  choices?: AssistantBook[];
  results?: AssistantBook[];
  processing?: boolean;
  progress?: AssistantProgress[];
}
export interface AssistantModel {
  id: number;
  configKey: string;
  provider: string;
  adapterKey: string;
  modelName: string;
  baseUrl: string;
  secretRef: string | null;
  toolMode: string;
  capabilities: unknown;
  options: Record<string, unknown> | null;
  enabled: boolean;
}
export interface AssistantDefinition extends AssistantAction {
  inputSchema: Record<string, unknown>;
  handlerKey: string;
  permissionKey: string | null;
  enabled: boolean;
}

@Injectable({ providedIn: 'root' })
export class AssistantApiService {
  private readonly http = inject(HttpClient);
  private readonly base = inject(API_CONFIG).baseUrl.replace(/\/$/, '') + '/assistant';
  private context(background: boolean) {
    return new HttpContext().set(BACKGROUND_AUTH_REQUEST, background);
  }
  capabilities(background = false) {
    return this.http.get<AssistantCapabilities>(this.base + '/capabilities', {
      context: this.context(background),
    });
  }
  start(input: { requestKey: string; message: string; uiContext?: AssistantPageContext }) {
    return this.http.post<AssistantRun>(this.base + '/runs', input, {
      params: { background: true },
    });
  }
  run(id: number) {
    return this.http.get<AssistantRun>(`${this.base}/runs/${id}`);
  }
  continue(id: number, input: { message?: string; bookId?: number }) {
    return this.http.post<AssistantRun>(`${this.base}/runs/${id}/continue`, input, {
      params: { background: true },
    });
  }
  cancel(id: number) {
    return this.http.post<AssistantRun>(`${this.base}/runs/${id}/cancel`, {});
  }
  claim(run: number, step: AssistantStep) {
    return this.http.post<AssistantRun>(
      `${this.base}/runs/${run}/steps/${step.id}/claim`,
      { actionKey: step.actionKey, actionVersion: step.actionVersion },
      { context: this.context(true) },
    );
  }
  acknowledge(run: number, step: AssistantStep, status: 'SUCCEEDED' | 'FAILED') {
    return this.http.post<AssistantRun>(
      `${this.base}/runs/${run}/steps/${step.id}/ack`,
      { actionKey: step.actionKey, actionVersion: step.actionVersion, status },
      { context: this.context(true), params: { background: true } },
    );
  }
  book(id: number, runId: number, stepId: number) {
    return this.http.get<Book>(`${this.base}/books/${id}`, {
      params: { runId, stepId },
      context: this.context(true),
    });
  }
  models() {
    return this.http.get<AssistantModel[]>(this.base + '/admin/models');
  }
  saveModel(key: string, input: unknown) {
    return this.http.put<AssistantModel>(
      `${this.base}/admin/models/${encodeURIComponent(key)}`,
      input,
    );
  }
  verifyModel(key: string, enable: boolean) {
    return this.http.post<AssistantModel>(
      `${this.base}/admin/models/${encodeURIComponent(key)}/verify`,
      { enable },
    );
  }
  definitions() {
    return this.http.get<AssistantDefinition[]>(this.base + '/admin/actions');
  }
  saveDefinition(definition: AssistantDefinition) {
    const {
      actionKey,
      version,
      description,
      inputSchema,
      executor,
      handlerKey,
      permissionKey,
      enabled,
    } = definition;
    return this.http.put<AssistantDefinition>(
      `${this.base}/admin/actions/${encodeURIComponent(actionKey)}/${version}`,
      { description, inputSchema, executor, handlerKey, permissionKey, enabled },
    );
  }
}
