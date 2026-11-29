package com.book.assistant;

import com.book.assistant.AssistantModels.Acknowledgment;
import com.book.assistant.AssistantModels.Action;
import com.book.assistant.AssistantModels.ActionInput;
import com.book.assistant.AssistantModels.BookView;
import com.book.assistant.AssistantModels.Capabilities;
import com.book.assistant.AssistantModels.ContinueRun;
import com.book.assistant.AssistantModels.CreateRun;
import com.book.assistant.AssistantModels.ModelConfig;
import com.book.assistant.AssistantModels.ModelInput;
import com.book.assistant.AssistantModels.RunView;
import com.book.assistant.AssistantModels.StepIdentity;
import com.book.assistant.AssistantModels.VerifyInput;
import com.book.user.security.UserPrincipal;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/assistant")
public class AssistantController {
    private final AssistantService assistant;
    public AssistantController(AssistantService assistant) { this.assistant = assistant; }
    @GetMapping("/capabilities") public ResponseEntity<Capabilities> capabilities(@AuthenticationPrincipal UserPrincipal actor) { return privateResponse(assistant.capabilities(actor)); }
    @PostMapping("/runs") public ResponseEntity<RunView> create(@AuthenticationPrincipal UserPrincipal actor, @RequestBody CreateRun input, @RequestParam(defaultValue = "false") boolean background) { return privateResponse(assistant.create(actor, input, background)); }
    @GetMapping("/runs/{runId}") public ResponseEntity<RunView> get(@AuthenticationPrincipal UserPrincipal actor, @PathVariable long runId) { return privateResponse(assistant.get(actor, runId)); }
    @PostMapping("/runs/{runId}/continue") public ResponseEntity<RunView> continueRun(@AuthenticationPrincipal UserPrincipal actor, @PathVariable long runId, @RequestBody ContinueRun input, @RequestParam(defaultValue = "false") boolean background) { return privateResponse(assistant.continueRun(actor, runId, input, background)); }
    @PostMapping("/runs/{runId}/cancel") public ResponseEntity<RunView> cancel(@AuthenticationPrincipal UserPrincipal actor, @PathVariable long runId) { return privateResponse(assistant.cancel(actor, runId)); }
    @PostMapping("/runs/{runId}/steps/{stepId}/claim") public ResponseEntity<RunView> claim(@AuthenticationPrincipal UserPrincipal actor, @PathVariable long runId, @PathVariable long stepId, @RequestBody StepIdentity input) { return privateResponse(assistant.claim(actor, runId, stepId, input)); }
    @PostMapping("/runs/{runId}/steps/{stepId}/ack") public ResponseEntity<RunView> acknowledge(@AuthenticationPrincipal UserPrincipal actor, @PathVariable long runId, @PathVariable long stepId, @RequestBody Acknowledgment input, @RequestParam(defaultValue = "false") boolean background) { return privateResponse(assistant.acknowledge(actor, runId, stepId, input, background)); }
    @GetMapping("/books/{bookId}") public ResponseEntity<BookView> book(@AuthenticationPrincipal UserPrincipal actor, @PathVariable long bookId, @RequestParam long runId, @RequestParam long stepId) { return privateResponse(assistant.book(actor, bookId, runId, stepId)); }
    @GetMapping("/admin/models") public ResponseEntity<List<ModelConfig>> models(@AuthenticationPrincipal UserPrincipal actor) { return privateResponse(assistant.models(actor)); }
    @PutMapping("/admin/models/{configKey}") public ResponseEntity<ModelConfig> saveModel(@AuthenticationPrincipal UserPrincipal actor, @PathVariable String configKey, @RequestBody ModelInput input) { return privateResponse(assistant.saveModel(actor, configKey, input)); }
    @PostMapping("/admin/models/{configKey}/verify") public ResponseEntity<ModelConfig> verifyModel(@AuthenticationPrincipal UserPrincipal actor, @PathVariable String configKey, @RequestBody(required = false) VerifyInput input) { return privateResponse(assistant.verifyModel(actor, configKey, input)); }
    @GetMapping("/admin/actions") public ResponseEntity<List<Action>> actions(@AuthenticationPrincipal UserPrincipal actor) { return privateResponse(assistant.actions(actor)); }
    @PutMapping("/admin/actions/{actionKey}/{version}") public ResponseEntity<Action> saveAction(@AuthenticationPrincipal UserPrincipal actor, @PathVariable String actionKey, @PathVariable int version, @RequestBody ActionInput input) { return privateResponse(assistant.saveAction(actor, actionKey, version, input)); }
    private static <T> ResponseEntity<T> privateResponse(T body) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body); }
}
