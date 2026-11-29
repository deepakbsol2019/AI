import { DeferBlockBehavior, TestBed } from '@angular/core/testing';
import { App } from './app';
import { Component } from '@angular/core';
import { AssistantComponent } from './features/assistant/assistant.component';

@Component({ selector: 'app-global-assistant', template: '' })
class AssistantShellFixture {}

describe('App', () => {
  beforeEach(async () => {
    TestBed.overrideComponent(App, {
      remove: { imports: [AssistantComponent] },
      add: { imports: [AssistantShellFixture] },
    });
    await TestBed.configureTestingModule({
      imports: [App],
      deferBlockBehavior: DeferBlockBehavior.Playthrough,
    }).compileComponents();
  });

  it('should create the app', () => {
    const fixture = TestBed.createComponent(App);
    const app = fixture.componentInstance;
    expect(app).toBeTruthy();
  });

  it('renders the router outlet for the lazy Home route', async () => {
    const fixture = TestBed.createComponent(App);
    await fixture.whenStable();
    const compiled = fixture.nativeElement as HTMLElement;
    expect(compiled.querySelector('router-outlet')).not.toBeNull();
    expect(compiled.querySelectorAll('app-global-assistant')).toHaveLength(1);
  });
});
