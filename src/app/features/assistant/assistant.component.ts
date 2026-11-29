import { DOCUMENT } from '@angular/common';
import {
  afterNextRender,
  afterRenderEffect,
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  ElementRef,
  inject,
  viewChild,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { AssistantService } from './assistant.service';

@Component({
  selector: 'app-global-assistant',
  imports: [FormsModule, RouterLink],
  templateUrl: './assistant.component.html',
  styleUrl: './assistant.component.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AssistantComponent {
  readonly assistant = inject(AssistantService);
  private readonly document = inject(DOCUMENT);
  private readonly destroy = inject(DestroyRef);
  private readonly floating = viewChild<ElementRef<HTMLElement>>('floating');
  constructor() {
    afterRenderEffect(() => {
      this.assistant.messages();
      this.assistant.run();
      this.assistant.error();
      this.assistant.busy();
      this.assistant.opened();
      this.assistant.minimized();
      const feed = this.floating()?.nativeElement.querySelector<HTMLElement>('.assistant-feed');
      if (feed) feed.scrollTop = feed.scrollHeight;
    });
    afterNextRender(() => {
      // Native PDF/topics dialogs use the top layer. Move the same view, never create another
      // launcher or coordinator, so it stays usable in the active dialog and after navigation.
      const move = () => {
        const host = this.floating()?.nativeElement;
        if (!host || this.destroy.destroyed) return;
        const dialogs = this.document.querySelectorAll<HTMLDialogElement>('dialog[open]');
        const target = dialogs.item(dialogs.length - 1) ?? this.document.body;
        if (host.parentElement !== target) target.appendChild(host);
      };
      const observer = new MutationObserver(move);
      observer.observe(this.document.body, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ['open'],
      });
      move();
      this.destroy.onDestroy(() => {
        observer.disconnect();
        this.floating()?.nativeElement.remove();
      });
    });
  }
  label(key: string): string {
    return (
      (
        {
          OPEN_HOME: 'Open Home',
          SEARCH_BOOKS: 'Search books',
          OPEN_BOOK: 'Open book',
          VIEW_PDF: 'Open PDF viewer',
          SHOW_TOPICS: 'Show topics',
        } as Record<string, string>
      )[key] ?? 'Application action'
    );
  }
  state(status?: string): string {
    return (status || 'Ready').toLowerCase().replaceAll('_', ' ');
  }
}
