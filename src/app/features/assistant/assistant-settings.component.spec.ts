import { TestBed } from '@angular/core/testing';
import { signal } from '@angular/core';
import { of, throwError } from 'rxjs';
import { HttpErrorResponse } from '@angular/common/http';
import { AssistantSettingsComponent } from './assistant-settings.component';
import { AssistantApiService, AssistantDefinition, AssistantModel } from './assistant-api.service';
import { AssistantService } from './assistant.service';

const model: AssistantModel = {
  id: 1,
  configKey: 'default',
  provider: 'ollama',
  adapterKey: 'ollama',
  modelName: 'qwen2.5:7b',
  baseUrl: 'http://provider.internal:11434',
  secretRef: null,
  toolMode: 'STRUCTURED_JSON',
  capabilities: null,
  options: { temperature: 0 },
  enabled: false,
};
const definition: AssistantDefinition = {
  actionKey: 'VIEW_PDF',
  version: 1,
  description: 'Open a selected PDF',
  executor: 'FRONTEND',
  inputSchema: { type: 'object' },
  handlerKey: 'VIEW_PDF',
  permissionKey: 'ASSISTANT.VIEW_PDF',
  enabled: false,
};
describe('Assistant management settings', () => {
  let api: {
    models: ReturnType<typeof vi.fn>;
    definitions: ReturnType<typeof vi.fn>;
    saveModel: ReturnType<typeof vi.fn>;
    verifyModel: ReturnType<typeof vi.fn>;
    saveDefinition: ReturnType<typeof vi.fn>;
  };
  let access: ReturnType<typeof signal<{ available: boolean; manage: boolean; actions: never[] }>>;
  beforeEach(() => {
    access = signal({ available: true, manage: true, actions: [] });
    api = {
      models: vi.fn(() => of([model])),
      definitions: vi.fn(() => of([definition])),
      saveModel: vi.fn(() => of(model)),
      verifyModel: vi.fn(() =>
        of({ ...model, enabled: true, capabilities: { structuredJson: true } }),
      ),
      saveDefinition: vi.fn(() => of({ ...definition, enabled: true })),
    };
    TestBed.configureTestingModule({
      imports: [AssistantSettingsComponent],
      providers: [
        { provide: AssistantApiService, useValue: api },
        {
          provide: AssistantService,
          useValue: { capabilities: access, refreshCapabilities: vi.fn(async () => undefined) },
        },
      ],
    });
  });
  const page = async () => {
    const fixture = TestBed.createComponent(AssistantSettingsComponent);
    await fixture.whenStable();
    fixture.detectChanges();
    return fixture;
  };
  it('does not load protected configuration for an ordinary assistant user', async () => {
    access.set({ available: true, manage: false, actions: [] });
    const fixture = await page();
    expect(api.models).not.toHaveBeenCalled();
    expect(api.definitions).not.toHaveBeenCalled();
    expect(fixture.nativeElement.textContent).toContain('management permission is required');
  });
  it('saves configured references/options and keeps unverified changes disabled', async () => {
    const fixture = await page();
    const component = fixture.componentInstance;
    component.form.controls.secretRef.setValue('env:ASSISTANT_SECRET_PROXY');
    component.form.controls.options.setValue('{"temperature":0.2}');
    await component.save();
    expect(api.saveModel).toHaveBeenCalledExactlyOnceWith(
      'default',
      expect.objectContaining({
        secretRef: 'env:ASSISTANT_SECRET_PROXY',
        options: { temperature: 0.2 },
        enabled: false,
      }),
    );
    expect(component.notice()).toContain('saved disabled');
    expect(component.selected()?.enabled).toBe(false);
    expect(api.verifyModel).not.toHaveBeenCalled();
  });
  it('rejects non-object provider options locally without sending configuration', async () => {
    const component = (await page()).componentInstance;
    component.form.controls.options.setValue('[]');
    await component.save();
    expect(api.saveModel).not.toHaveBeenCalled();
    expect(component.error()).toContain('JSON object');
  });
  it('saves edits to an enabled configuration disabled so stale verification cannot be reused', async () => {
    api.models.mockReturnValue(of([{ ...model, enabled: true, capabilities: { verified: true } }]));
    const component = (await page()).componentInstance;
    component.form.controls.modelName.setValue('another-installed-model');
    await component.save();
    expect(api.saveModel).toHaveBeenCalledExactlyOnceWith(
      'default',
      expect.objectContaining({ modelName: 'another-installed-model', enabled: false }),
    );
    expect(api.verifyModel).not.toHaveBeenCalled();
  });
  it('performs explicit provider verification and keeps the seeded action version when toggling it', async () => {
    const component = (await page()).componentInstance;
    await component.verify(true);
    expect(api.verifyModel).toHaveBeenCalledExactlyOnceWith('default', true);
    expect(component.selected()?.enabled).toBe(true);
    await component.toggle(definition);
    expect(api.saveDefinition).toHaveBeenCalledExactlyOnceWith({ ...definition, enabled: true });
    expect(component.actions()[0].version).toBe(1);
  });
  it('does not claim a configuration succeeded after a rejected administration request', async () => {
    const component = (await page()).componentInstance;
    api.verifyModel.mockReturnValue(
      throwError(
        () =>
          new HttpErrorResponse({
            status: 403,
            error: { detail: 'Management access was revoked' },
          }),
      ),
    );
    await component.verify(true);
    expect(component.error()).toContain('revoked');
    expect(component.notice()).toBe('');
    expect(component.selected()?.enabled).toBe(false);
  });
});
