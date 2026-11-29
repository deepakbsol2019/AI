import { Component } from '@angular/core';
import { RouterOutlet } from '@angular/router';
import { NotificationOutletComponent } from './shared/ui/notification-outlet.component';
import { AssistantComponent } from './features/assistant/assistant.component';

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, NotificationOutletComponent, AssistantComponent],
  templateUrl: './app.html',
  styleUrl: './app.css',
})
export class App {}
