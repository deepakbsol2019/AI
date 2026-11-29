import { JsonPipe } from '@angular/common';
import { ChangeDetectionStrategy, Component, DestroyRef, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { firstValueFrom, forkJoin } from 'rxjs';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { AssistantApiService, AssistantDefinition, AssistantModel } from './assistant-api.service';
import { AssistantService } from './assistant.service';
import { apiErrorMessage } from '../../shared/utils/api-error';

@Component({
  selector: 'app-assistant-settings',
  imports: [ReactiveFormsModule, JsonPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <h1>Assistant settings</h1>
    <p>
      Configure a provider, verify its supported action format, and manage registered actions. User
      access is assigned through Role Management and User Management.
    </p>
    @if (error()) {
      <p class="auth-error" role="alert">{{ error() }}</p>
    }
    @if (notice()) {
      <p class="auth-success" role="status">{{ notice() }}</p>
    }
    @if (loading()) {
      <p role="status">Loading assistant settings…</p>
    }
    @if (authorized()) {
      <section aria-label="Model configuration">
        <h2>Model configurations</h2>
        <div class="settings-actions">
          @for (model of models(); track model.configKey) {
            <button
              type="button"
              class="btn btn-outline-primary"
              [disabled]="busy()"
              (click)="edit(model)"
            >
              {{ model.configKey }} — {{ model.enabled ? 'enabled' : 'disabled' }}
            </button>
          }
        </div>
        <form [formGroup]="form" (ngSubmit)="save()" class="model-form">
          <label for="assistant-config-key">Configuration key</label
          ><input
            id="assistant-config-key"
            class="form-control"
            formControlName="configKey"
            maxlength="100"
          />
          <label for="assistant-provider">Provider</label
          ><input
            id="assistant-provider"
            class="form-control"
            formControlName="provider"
            maxlength="40"
          />
          <label for="assistant-adapter">Registered adapter</label
          ><input
            id="assistant-adapter"
            class="form-control"
            formControlName="adapterKey"
            maxlength="64"
          />
          <label for="assistant-model">Model name</label
          ><input
            id="assistant-model"
            class="form-control"
            formControlName="modelName"
            maxlength="255"
          />
          <label for="assistant-endpoint">Provider endpoint</label
          ><input
            id="assistant-endpoint"
            class="form-control"
            formControlName="baseUrl"
            maxlength="2048"
          />
          <label for="assistant-secret-ref">Secret reference (optional)</label
          ><input
            id="assistant-secret-ref"
            class="form-control"
            formControlName="secretRef"
            maxlength="255"
            placeholder="env:ASSISTANT_SECRET_NAME"
          />
          <p class="small">Enter a configured secret reference, never the secret value.</p>
          <label for="assistant-tool-mode">Action format</label
          ><select id="assistant-tool-mode" class="form-select" formControlName="toolMode">
            <option value="STRUCTURED_JSON">Structured JSON</option>
            <option value="NATIVE_TOOLS">Native tools</option>
          </select>
          <label for="assistant-options">Provider options (JSON object)</label
          ><textarea
            id="assistant-options"
            class="form-control"
            formControlName="options"
            rows="4"
          ></textarea>
          <div class="settings-actions">
            <button class="btn btn-primary" type="submit" [disabled]="busy() || form.invalid">
              Save settings
            </button>
            <button
              class="btn btn-outline-primary"
              type="button"
              [disabled]="busy() || !selected() || form.dirty"
              (click)="verify(false)"
            >
              Test configured provider
            </button>
            <button
              class="btn btn-primary"
              type="button"
              [disabled]="busy() || !selected() || form.dirty"
              (click)="verify(true)"
            >
              Verify and enable
            </button>
            @if (selected()?.enabled) {
              <button
                class="btn btn-outline-danger"
                type="button"
                [disabled]="busy() || form.dirty"
                (click)="disable()"
              >
                Disable configuration
              </button>
            }
          </div>
          <p class="small">
            Changed settings remain disabled until a real provider probe succeeds. Endpoint
            addresses must be reachable from the backend deployment.
          </p>
        </form>
        @if (selected(); as model) {
          <details>
            <summary>Verified capabilities</summary>
            <pre>{{ model.capabilities | json }}</pre>
          </details>
        }
      </section>
      <section aria-label="Registered assistant actions">
        <h2>Registered actions</h2>
        <p>
          Enabling an action never grants users permission to execute it. Used action versions
          retain their original contracts.
        </p>
        <ul class="action-definitions">
          @for (action of actions(); track action.actionKey + ':' + action.version) {
            <li>
              <strong>{{ action.actionKey }} v{{ action.version }}</strong>
              <p>{{ action.description }}</p>
              <small
                >{{ action.executor }} · {{ action.permissionKey || 'No permission mapping' }} ·
                {{ action.handlerKey }}</small
              >
              <button
                type="button"
                class="btn btn-outline-primary"
                [disabled]="busy()"
                (click)="toggle(action)"
              >
                {{ action.enabled ? 'Disable' : 'Enable' }} {{ action.actionKey }}
              </button>
            </li>
          }
        </ul>
      </section>
    }
  `,
  styles: `
    :host {
      display: block;
      min-width: 0;
    }
    .model-form {
      max-width: 44rem;
      display: grid;
      gap: 0.5rem;
    }
    .settings-actions {
      display: flex;
      flex-wrap: wrap;
      gap: 0.5rem;
      margin-block: 0.75rem;
    }
    section {
      margin-block: 1.5rem;
    }
    pre {
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }
    .action-definitions {
      list-style: none;
      padding: 0;
    }
    .action-definitions li {
      border: 1px solid #ced9e7;
      border-radius: 0.5rem;
      padding: 0.75rem;
      margin: 0.65rem 0;
    }
    .action-definitions button {
      display: block;
      margin-top: 0.6rem;
    }
    .action-definitions p {
      margin-block: 0.4rem;
    }
    label {
      font-weight: 600;
    }
  `,
})
export class AssistantSettingsComponent {
  private readonly api = inject(AssistantApiService);
  private readonly assistant = inject(AssistantService);
  private readonly destroy = inject(DestroyRef);
  private readonly fb = inject(FormBuilder).nonNullable;
  readonly authorized = signal(false);
  readonly loading = signal(true);
  readonly busy = signal(false);
  readonly error = signal('');
  readonly notice = signal('');
  readonly models = signal<AssistantModel[]>([]);
  readonly actions = signal<AssistantDefinition[]>([]);
  readonly selected = signal<AssistantModel | null>(null);
  readonly form = this.fb.group({
    configKey: ['default', Validators.required],
    provider: ['ollama', Validators.required],
    adapterKey: ['ollama', Validators.required],
    modelName: ['qwen2.5:7b', Validators.required],
    baseUrl: ['', Validators.required],
    secretRef: [''],
    toolMode: ['STRUCTURED_JSON', Validators.required],
    options: ['{}', Validators.required],
  });
  constructor() {
    void this.load();
  }
  private async load(): Promise<void> {
    try {
      await this.assistant.refreshCapabilities();
      if (!this.assistant.capabilities()?.manage)
        throw new Error('Assistant management permission is required.');
      this.authorized.set(true);
      const data = await firstValueFrom(
        forkJoin({ models: this.api.models(), actions: this.api.definitions() }).pipe(
          takeUntilDestroyed(this.destroy),
        ),
      );
      this.models.set(data.models);
      this.actions.set(data.actions);
      if (data.models.length)
        this.edit(data.models.find((model) => model.configKey === 'default') ?? data.models[0]);
    } catch (failure) {
      this.error.set(await apiErrorMessage(failure));
    } finally {
      this.loading.set(false);
    }
  }
  edit(model: AssistantModel): void {
    this.selected.set(model);
    this.form.reset({
      configKey: model.configKey,
      provider: model.provider,
      adapterKey: model.adapterKey,
      modelName: model.modelName,
      baseUrl: model.baseUrl,
      secretRef: model.secretRef ?? '',
      toolMode: model.toolMode,
      options: JSON.stringify(model.options ?? {}, null, 2),
    });
  }
  async save(): Promise<void> {
    await this.saveEnabled(false);
  }
  async disable(): Promise<void> {
    await this.saveEnabled(false);
  }
  private async saveEnabled(enabled: boolean): Promise<void> {
    if (this.busy() || this.form.invalid || !this.authorized()) return;
    await this.work(async () => {
      const { configKey, options: raw, ...value } = this.form.getRawValue();
      const options: unknown = JSON.parse(raw);
      if (!options || typeof options !== 'object' || Array.isArray(options))
        throw new Error('Provider options must be a JSON object.');
      const model = await firstValueFrom(
        this.api
          .saveModel(configKey.trim(), {
            ...value,
            secretRef: value.secretRef.trim() || null,
            options,
            enabled,
          })
          .pipe(takeUntilDestroyed(this.destroy)),
      );
      this.replaceModel(model);
      this.notice.set(
        model.enabled
          ? 'Configuration saved.'
          : 'Configuration saved disabled. Verify the provider before enabling it.',
      );
    });
  }
  async verify(enable: boolean): Promise<void> {
    const model = this.selected();
    if (!model || this.busy() || this.form.dirty) return;
    await this.work(async () => {
      this.replaceModel(
        await firstValueFrom(
          this.api.verifyModel(model.configKey, enable).pipe(takeUntilDestroyed(this.destroy)),
        ),
      );
      this.notice.set(
        enable
          ? 'Provider verification succeeded and configuration is enabled.'
          : 'Provider verification succeeded.',
      );
    });
  }
  async toggle(action: AssistantDefinition): Promise<void> {
    if (this.busy()) return;
    await this.work(async () => {
      const saved = await firstValueFrom(
        this.api
          .saveDefinition({ ...action, enabled: !action.enabled })
          .pipe(takeUntilDestroyed(this.destroy)),
      );
      this.actions.update((items) =>
        items.map((item) =>
          item.actionKey === saved.actionKey && item.version === saved.version ? saved : item,
        ),
      );
      this.notice.set('Action configuration saved.');
    });
  }
  private replaceModel(model: AssistantModel): void {
    this.models.update((items) => [
      ...items.filter((item) => item.configKey !== model.configKey),
      model,
    ]);
    this.edit(model);
  }
  private async work(operation: () => Promise<void>): Promise<void> {
    this.busy.set(true);
    this.error.set('');
    this.notice.set('');
    try {
      await operation();
    } catch (failure) {
      this.error.set(await apiErrorMessage(failure));
    } finally {
      this.busy.set(false);
    }
  }
}
