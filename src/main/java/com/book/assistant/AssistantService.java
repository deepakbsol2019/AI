package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import com.book.user.security.TenantContext;
import com.book.user.security.UserPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Coordinates one provider-selected action at a time; durable state never includes action results. */
@Service
public class AssistantService {
    private static final int MAX_ACTIONS = 8;
    private static final long RUNTIME_MILLIS = 30 * 60 * 1000L;
    private final AssistantRepository repository;
    private final AssistantAccess access;
    private final AssistantHandlers handlers;
    private final AssistantProviderRegistry providers;
    private final AssistantInputPolicy inputs;
    private final Map<Long,RuntimeState> runtime = new ConcurrentHashMap<>();
    // Admission is bounded by the transient runtime limit, with at most one worker per run.
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private static final class RuntimeState {
        final ModelConfig model;
        final List<Map<String,Object>> observations = new ArrayList<>();
        final Set<Long> allowedBooks = new HashSet<>();
        final long created = System.currentTimeMillis();
        final AtomicBoolean processing = new AtomicBoolean();
        private final Object progressLock = new Object();
        volatile List<BookChoice> results = List.of();
        volatile List<Progress> progress = List.of();
        volatile String message = "Processing your request.";
        boolean needsSelection;
        RuntimeState(ModelConfig model) { this.model = model; }
        void event(String code, String message) {
            synchronized (progressLock) {
                int sequence = progress.isEmpty() ? 1 : progress.getLast().sequence() + 1;
                var updates = new ArrayList<>(progress);
                updates.add(new Progress(sequence, code, message));
                progress = List.copyOf(updates.subList(Math.max(0, updates.size() - 64), updates.size()));
                this.message = message;
            }
        }
    }
    public AssistantService(AssistantRepository repository, AssistantAccess access, AssistantHandlers handlers,
            AssistantProviderRegistry providers, AssistantInputPolicy inputs) {
        this.repository = repository; this.access = access; this.handlers = handlers; this.providers = providers; this.inputs = inputs;
    }
    public Capabilities capabilities(UserPrincipal principal) {
        UserPrincipal actor = access.require(principal);
        return new Capabilities(true, canManage(actor), advertised(actor));
    }
    private boolean canManage(UserPrincipal actor) {
        try { access.manage(actor); return true; } catch (ResponseStatusException denied) { return false; }
    }
    private List<Action> advertised(UserPrincipal actor) {
        return repository.actions().stream().filter(Action::enabled).filter(action -> {
            try { handlers.definition(action); access.action(actor, action); return true; }
            catch (ResponseStatusException invalid) { return false; }
        }).toList();
    }
    public RunView create(UserPrincipal principal, CreateRun request) {
        return create(principal, request, false);
    }
    public RunView create(UserPrincipal principal, CreateRun request, boolean background) {
        UserPrincipal actor = access.require(principal);
        if (request == null) throw AssistantSchema.invalid("An assistant request is required.");
        String key;
        try { key = UUID.fromString(request.requestKey()).toString(); } catch (RuntimeException invalid) { throw AssistantSchema.invalid("A valid application-generated request UUID is required."); }
        String message = text(request.message(), 8000, "Enter a request of at most 8000 characters."); inputs.check(message);
        Map<String,Object> context = context(request.uiContext());
        if (context.get("selectedBookId") instanceof Number book) access.resource(actor, book.longValue());
        var existing = repository.existing(actor.userId(), actor.tenantId(), key, message, context);
        if (existing.isPresent()) return get(actor, existing.get().id());
        ModelConfig model = repository.configured(); providers.verified(model);
        Creation creation = repository.reserve(actor.userId(), actor.tenantId(), key, message, context, model);
        if (!creation.created()) return get(actor, creation.run().id());
        RuntimeState state = new RuntimeState(model);
        state.event("ACCEPTED", "Request accepted. Preparing the next action.");
        if (context.get("selectedBookId") instanceof Number book) state.allowedBooks.add(book.longValue());
        synchronized (runtime) {
            prune();
            if (runtime.size() >= 256) { repository.state(creation.run(), "FAILED"); throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The assistant is busy; try a new request later."); }
            runtime.put(creation.run().id(), state);
        }
        Run started = repository.start(creation.run());
        execute(actor, started, state, background);
        return view(actor, started.id(), state);
    }
    public RunView get(UserPrincipal principal, long id) {
        UserPrincipal actor = access.require(principal); Run run = owned(actor, id);
        prune(); RuntimeState state = runtime.get(id);
        // Runtime may be publishing on another request or belong to another application node.
        // Absence here is never evidence that the durable run failed, and never authorizes replay.
        return view(actor, id, state);
    }
    public RunView continueRun(UserPrincipal principal, long id, ContinueRun input) {
        return continueRun(principal, id, input, false);
    }
    public RunView continueRun(UserPrincipal principal, long id, ContinueRun input, boolean background) {
        UserPrincipal actor = access.require(principal); Run run = owned(actor, id); RuntimeState state = live(run);
        if (input == null) throw AssistantSchema.invalid("Supply the missing request detail or select a book.");
        if (state.processing.get()) throw AssistantRepository.conflict("This request is already processing. Wait for its current action.");
        synchronized (state) {
            Run current = owned(actor, id);
            if (state.processing.get() || !"WAITING_USER".equals(current.status()))
                throw AssistantRepository.conflict("This run is not waiting for input.");
            var context = new LinkedHashMap<>(current.uiContext());
            if (input.bookId() != null) {
                access.resource(actor, input.bookId());
                if (!state.results.stream().anyMatch(book -> book.bookId() == input.bookId())) throw AssistantSchema.invalid("Select a book from this request's actual matching records.");
                context.put("resolvedBookId", input.bookId());
            }
            boolean clarified = input.message() != null && !input.message().isBlank();
            if (clarified) {
                String clarification = text(input.message(), 2000, "Keep the clarification within 2000 characters."); inputs.check(clarification);
                context.put("clarification", clarification);
            }
            if (input.bookId() == null && !clarified) throw AssistantSchema.invalid("Supply the missing request detail or select a book.");
            Run resumed = repository.resume(current, context);
            if (input.bookId() != null) { state.allowedBooks.clear(); state.allowedBooks.add(input.bookId()); state.needsSelection = false; }
            else { state.results = List.of(); state.allowedBooks.clear(); state.needsSelection = false; }
            state.event("ACCEPTED", "Continuing with your selected book or clarification.");
            execute(actor, resumed, state, background);
            return view(actor, id, state);
        }
    }
    public RunView claim(UserPrincipal principal, long id, long stepId, StepIdentity identity) {
        UserPrincipal actor = access.require(principal); Run run = owned(actor, id); RuntimeState state = live(run);
        synchronized (state) {
            if (identity == null) throw AssistantSchema.invalid("The expected action identity is required.");
            Step step = repository.step(run, stepId); Action action = currentAction(actor, state, step);
            repository.claim(run, stepId, identity, action, current -> handlers.validate(actor, current, step.arguments()));
            state.event("VIEW_PDF".equals(action.actionKey()) ? "OPENING_VIEWER" : "OPENING_VIEW",
                    "VIEW_PDF".equals(action.actionKey()) ? "Opening the PDF viewer for the selected book." : "Opening the requested application view.");
            return view(actor, id, state);
        }
    }
    public RunView acknowledge(UserPrincipal principal, long id, long stepId, Acknowledgment acknowledgment) {
        return acknowledge(principal, id, stepId, acknowledgment, false);
    }
    public RunView acknowledge(UserPrincipal principal, long id, long stepId, Acknowledgment acknowledgment, boolean background) {
        UserPrincipal actor = access.require(principal); Run run = owned(actor, id);
        if (acknowledgment == null) throw AssistantSchema.invalid("An action completion acknowledgment is required.");
        RuntimeState state = runtime.get(id);
        Step step = repository.step(run, stepId);
        // A duplicate confirmed ACK is idempotent, but still requires today's action/resource access.
        Action action = repository.action(step.actionKey(), step.actionVersion()); handlers.validate(actor, action, step.arguments());
        if (state == null && !Set.of("SUCCEEDED", "FAILED").contains(step.status())) throw AssistantRepository.conflict("The transient run expired. Start a new request; an uncertain action will not be repeated automatically.");
        if (Set.of("SUCCEEDED", "FAILED").contains(step.status())) {
            // An ACK retry must not wait on a later model/network turn or schedule that turn again.
            repository.acknowledge(run, stepId, acknowledgment, handlers.label(action), action, current -> handlers.validate(actor, current, step.arguments()));
            return view(actor, id, state);
        }
        Object monitor = state == null ? this : state;
        synchronized (monitor) {
            boolean changed = repository.acknowledge(run, stepId, acknowledgment, handlers.label(action), action, current -> handlers.validate(actor, current, step.arguments()));
            if (state != null) {
                if (changed && "SUCCEEDED".equals(acknowledgment.status())) {
                    state.observations.add(Map.of("actionKey", action.actionKey(), "status", "SUCCEEDED"));
                    state.event("VIEW_OPENED", handlers.label(action) + ".");
                    Run current = owned(actor, id);
                    if (AssistantScope.of(current).completedByFrontend(repository.steps(current))) {
                        state.event("COMPLETED", "Requested application view opened."); repository.state(current, "SUCCEEDED");
                    } else execute(actor, current, state, background);
                } else if (changed) state.event("FAILED", "The application view could not be opened. No successful completion was recorded.");
            }
            return view(actor, id, state);
        }
    }
    public RunView cancel(UserPrincipal principal, long id) {
        UserPrincipal actor = access.require(principal); Run run = owned(actor, id);
        repository.state(run, "CANCELLED"); RuntimeState state = runtime.get(id);
        if (state != null && "CANCELLED".equals(owned(actor, id).status())) state.event("CANCELLED", "Run cancelled. Completed actions remain recorded; no action is automatically repeated.");
        return view(actor, id, state);
    }
    @PreDestroy
    public void shutdown() { workers.shutdownNow(); }

    private void execute(UserPrincipal actor, Run run, RuntimeState state, boolean background) {
        if (!state.processing.compareAndSet(false, true))
            throw AssistantRepository.conflict("This request is already processing. Its current action will not be repeated.");
        if (!background) {
            advance(actor, run, state);
            return;
        }
        try {
            workers.execute(() -> {
                // Background threads do not inherit the authenticated request's ThreadLocal scope.
                // All real search repositories must retain this actor's tenant boundary.
                try (var ignored = TenantContext.use(actor.tenantId(), actor.userId(), false)) {
                    advance(actor, run, state);
                } catch (RuntimeException failure) {
                    // advance has already recorded a safe failure. Never log private prompts/results.
                }
            });
        } catch (RejectedExecutionException unavailable) {
            state.processing.set(false);
            repository.state(run, "FAILED");
            state.event("FAILED", "The assistant is shutting down. Start a new request after reconnecting.");
        }
    }
    private void advance(UserPrincipal actor, Run expected, RuntimeState state) {
        synchronized (state) {
            try {
                for (int iteration = 0; iteration <= MAX_ACTIONS; iteration++) {
                    Run run = owned(actor, expected.id());
                    if (!"RUNNING".equals(run.status())) return;
                    access.require(actor); validModel(state); inputs.check(run.userRequest()); inputs.check(Objects.toString(run.uiContext().get("clarification"), null));
                    List<Step> steps = repository.steps(run);
                    if (steps.stream().anyMatch(step -> Set.of("DISPATCHED", "RUNNING", "PENDING").contains(step.status()))) return;
                    if (steps.size() >= MAX_ACTIONS) throw AssistantRepository.conflict("This request reached the action limit. Refine the request before trying again.");
                    List<Action> actions = advertised(actor);
                    if (actions.isEmpty()) throw AssistantAccess.denied();
                    Set<String> permitted = new HashSet<>(); actions.forEach(action -> permitted.add(action.actionKey()));
                    if (!permitted.containsAll(AssistantScope.of(run).requiredActions())) throw AssistantAccess.denied();
                    state.event("PLANNING", "Checking the request and choosing an available application action.");
                    Decision decision = providers.adapter(state.model).next(state.model, actions, run.userRequest(), run.uiContext(), List.copyOf(state.observations));
                    access.require(actor); validModel(state);
                    if (!"RUNNING".equals(owned(actor, run.id()).status())) return;
                    if (decision.question() != null) {
                        state.event("WAITING_INPUT", decision.question()); repository.state(run, "WAITING_USER"); return;
                    }
                    if (decision.done()) {
                        if (steps.isEmpty()) { state.event("WAITING_INPUT", "Specify the application operation or book you want."); repository.state(run, "WAITING_USER"); return; }
                        if (!AssistantScope.of(run).requiredViewsComplete(steps)) throw AssistantRepository.conflict("The provider stopped before the requested application view was opened. No viewer completion was recorded.");
                        state.event("COMPLETED", "Requested actions completed."); repository.state(run, "SUCCEEDED"); return;
                    }
                    Call call = decision.action();
                    if (call == null || call.actionKey() == null || call.arguments() == null || call.providerCallId() != null && call.providerCallId().length() > 255)
                        throw AssistantSchema.invalid("The provider returned an invalid action contract.");
                    Action action = repository.action(call.actionKey(), call.version());
                    handlers.validate(actor, action, call.arguments());
                    AssistantScope.of(run).check(action);
                    if (actions.stream().noneMatch(available -> available.actionKey().equals(action.actionKey()) && available.version() == action.version())) throw AssistantAccess.denied();
                    for (Object value : call.arguments().values()) if (value instanceof String text) inputs.check(text);
                    if (call.arguments().get("bookId") instanceof Number book) {
                        long bookId = book.longValue();
                        if (state.needsSelection && !run.uiContext().containsKey("resolvedBookId")) {
                            state.event("WAITING_SELECTION", "Several books match. Select the intended book or refine your request."); repository.state(run, "WAITING_USER"); return;
                        }
                        if (!state.allowedBooks.contains(bookId)) throw AssistantRepository.conflict("The provider selected a book ID that was not resolved from this request's actual records or selected input.");
                    }
                    if (steps.stream().anyMatch(step -> step.actionKey().equals(action.actionKey()) && step.arguments().equals(call.arguments()) && "SUCCEEDED".equals(step.status())))
                        throw AssistantRepository.conflict("The provider repeated an already completed action. It was not executed again.");
                    Step step = repository.plan(run, action, call);
                    if ("FRONTEND".equals(action.executor())) { state.event("FRONTEND_READY", "VIEW_PDF".equals(action.actionKey()) ? "The selected book is ready to open in the PDF viewer." : "The requested application view is ready to open."); return; }
                    try {
                        state.event("SEARCHING", "Searching your accessible books.");
                        List<BookChoice> results = repository.executeBackend(run, step.id(), action, current -> {
                            List<BookChoice> output = handlers.search(actor, current, call.arguments());
                            // A revocation during the operation cannot produce completion history.
                            handlers.validate(actor, current, call.arguments());
                            return output;
                        }, handlers.label(action));
                        state.results = results; state.allowedBooks.clear(); results.forEach(book -> state.allowedBooks.add(book.bookId()));
                        state.needsSelection = results.size() > 1;
                        state.observations.add(Map.of("actionKey", action.actionKey(), "status", "SUCCEEDED", "query", call.arguments().get("query"), "records", results));
                        if (results.isEmpty()) { state.event("NO_RESULTS", "No matching books were found. Check the title or author, try a shorter search, or upload the book if you have access."); repository.state(run, "WAITING_USER"); return; }
                        state.event("RESULTS_FOUND", "Found " + results.size() + " matching book" + (results.size() == 1 ? "." : "s in the returned results."));
                        if (state.needsSelection && AssistantScope.of(run).requiredActions().stream().anyMatch(key -> Set.of("OPEN_BOOK", "VIEW_PDF", "SHOW_TOPICS").contains(key))) {
                            state.event("WAITING_SELECTION", "Several books match. Select the intended book below to continue, or refine your request.");
                            repository.state(run, "WAITING_USER"); return;
                        }
                    } catch (RuntimeException failure) { repository.completeBackend(run, step.id(), false, handlers.label(action)); throw failure; }
                }
            } catch (RuntimeException failure) {
                if (!"CANCELLED".equals(owned(actor, expected.id()).status())) state.event("FAILED", failure instanceof ResponseStatusException response && response.getReason() != null ? response.getReason() : "The assistant could not complete this operation. Check configuration and permissions before submitting a new request.");
                repository.state(expected, "FAILED");
                if (failure instanceof ResponseStatusException response && (response.getStatusCode().value() == 401 || response.getStatusCode().value() == 403)) throw response;
            } finally { state.processing.set(false); }
        }
    }
    private Action currentAction(UserPrincipal actor, RuntimeState state, Step step) {
        validModel(state); Action action = repository.action(step.actionKey(), step.actionVersion()); handlers.validate(actor, action, step.arguments()); return action;
    }
    private void validModel(RuntimeState state) {
        ModelConfig current = repository.model(state.model.configKey()); providers.verified(current);
        if (!AssistantProviderRegistry.fingerprint(current).equals(AssistantProviderRegistry.fingerprint(state.model))) throw AssistantRepository.conflict("Model settings changed during this run. Submit a new request.");
    }
    private Run owned(UserPrincipal actor, long id) { if (id <= 0) throw AssistantRepository.missing(); return repository.run(id, actor.userId(), actor.tenantId()); }
    private RuntimeState live(Run run) {
        prune(); RuntimeState state = runtime.get(run.id());
        if (state == null) throw AssistantRepository.conflict("This transient run is unavailable on this server. Reconnect to the original instance or submit a new request; no uncertain action is repeated automatically.");
        return state;
    }
    private RunView view(UserPrincipal actor, long id, RuntimeState state) {
        // Read the worker fence first: once false, its durable transition has committed.
        // If it finishes during this read, one harmless extra poll observes the final state.
        boolean processing = state != null && state.processing.get();
        Run run = owned(actor, id);
        String message = state == null ? switch (run.status()) {
            case "SUCCEEDED" -> "Requested actions completed. Transient result lists are no longer retained.";
            case "CANCELLED" -> "Run cancelled.";
            default -> "This run's transient context is unavailable on this server. Its durable status is unchanged. Reconnect to the original instance or submit a new request; no action is repeated automatically.";
        } : state.message;
        List<BookChoice> visibleResults = state == null ? List.of() : state.results;
        if (!visibleResults.isEmpty()) {
            try {
                Action search = repository.action("SEARCH_BOOKS", 1); handlers.definition(search);
                if (!search.enabled()) throw AssistantAccess.denied();
                access.action(actor, search);
                for (BookChoice book : visibleResults) access.resource(actor, book.bookId());
            } catch (ResponseStatusException revoked) { visibleResults = List.of(); }
        }
        return new RunView(run.id(), run.requestKey(), run.status(), message, repository.steps(run), repository.history(run),
                "WAITING_USER".equals(run.status()) ? visibleResults : List.of(), visibleResults,
                processing && "RUNNING".equals(run.status()), state == null ? List.of() : state.progress);
    }
    private void prune() { long now = System.currentTimeMillis(); runtime.entrySet().removeIf(entry -> !entry.getValue().processing.get() && now - entry.getValue().created > RUNTIME_MILLIS); }
    private String text(String value, int limit, String message) { if (value == null || value.isBlank() || value.length() > limit) throw AssistantSchema.invalid(message); return value.strip(); }
    private Map<String,Object> context(Map<String,Object> input) {
        if (input == null) return Map.of();
        if (!Set.of("page", "pageTitle", "activeTab", "selectedBookId").containsAll(input.keySet())) throw AssistantSchema.invalid("UI context accepts page, pageTitle, activeTab and selectedBookId inputs only, never result data.");
        var context = new LinkedHashMap<String,Object>();
        if (input.get("page") != null) {
            String page = text(Objects.toString(input.get("page")), 2048, "Invalid current page input.");
            if (!page.startsWith("/") || page.startsWith("//")) throw AssistantSchema.invalid("The current page must be an application route."); context.put("page", page);
        }
        for (String key : List.of("pageTitle", "activeTab")) {
            if (input.get(key) != null) {
                if (!(input.get(key) instanceof String value)) throw AssistantSchema.invalid("Invalid current page context input.");
                context.put(key, text(value, "pageTitle".equals(key) ? 160 : 80, "Invalid current page context input."));
            }
        }
        if (input.get("selectedBookId") != null) {
            if (!(input.get("selectedBookId") instanceof Number number)) throw AssistantSchema.invalid("Invalid selected book ID.");
            long id; try { id = new java.math.BigDecimal(number.toString()).longValueExact(); } catch (RuntimeException invalid) { throw AssistantSchema.invalid("Invalid selected book ID."); }
            if (id <= 0) throw AssistantSchema.invalid("Invalid selected book ID."); context.put("selectedBookId", id);
        }
        return context;
    }
    public BookView book(UserPrincipal principal, long bookId, long runId, long stepId) {
        UserPrincipal actor = access.require(principal); Run run = owned(actor, runId); RuntimeState state = live(run);
        Step step = repository.step(run, stepId);
        if (!"RUNNING".equals(run.status()) || !"RUNNING".equals(step.status()) || !"FRONTEND".equals(step.executor())
                || !(step.arguments().get("bookId") instanceof Number selected) || selected.longValue() != bookId)
            throw AssistantRepository.conflict("Book lookup requires the matching claimed frontend action.");
        currentAction(actor, state, step);
        return BookView.from(handlers.book(actor, bookId));
    }
    public List<ModelConfig> models(UserPrincipal actor) { access.manage(actor); return repository.models(); }
    public ModelConfig saveModel(UserPrincipal actor, String key, ModelInput input) {
        access.manage(actor);
        if (key == null || !key.matches("[a-zA-Z][a-zA-Z0-9._-]{0,99}") || input == null) throw AssistantSchema.invalid("A valid model configuration key and settings are required.");
        ModelConfig candidate = new ModelConfig(0, key, input.provider(), input.adapterKey(), input.modelName(), input.baseUrl(), input.secretRef(), input.toolMode(), Map.of(), input.options() == null ? Map.of() : input.options(), false);
        providers.adapter(candidate);
        Map<String,Object> capabilities = Map.of(); boolean enabled = false;
        if (Boolean.TRUE.equals(input.enabled())) {
            ModelConfig previous = repository.model(key);
            if (!AssistantProviderRegistry.fingerprint(previous).equals(AssistantProviderRegistry.fingerprint(candidate)) || !Boolean.TRUE.equals(previous.capabilities().get("verified"))
                    || !AssistantProviderRegistry.fingerprint(candidate).equals(previous.capabilities().get("settingsFingerprint"))) throw AssistantRepository.conflict("Save the disabled settings, then verify the adapter/model before enabling them.");
            capabilities = previous.capabilities(); enabled = true;
        }
        return repository.saveModel(key, input, enabled, capabilities);
    }
    public ModelConfig verifyModel(UserPrincipal actor, String key, VerifyInput input) {
        access.manage(actor); ModelConfig model = repository.model(key);
        Map<String,Object> result = providers.adapter(model).verify(model);
        access.manage(actor); return repository.verified(model, result, input != null && Boolean.TRUE.equals(input.enable()));
    }
    public List<Action> actions(UserPrincipal actor) { access.manage(actor); return repository.actions(); }
    public Action saveAction(UserPrincipal actor, String key, int version, ActionInput input) {
        access.manage(actor);
        if (input == null || input.description() == null || input.description().isBlank() || input.description().length() > 4000) throw AssistantSchema.invalid("A bounded action description and contract are required.");
        Action definition = new Action(key, version, input.description(), input.inputSchema(), input.executor(), input.handlerKey(), input.permissionKey(), Boolean.TRUE.equals(input.enabled()));
        handlers.definition(definition);
        return repository.saveAction(key, version, input);
    }
}
