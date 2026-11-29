package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import static com.book.assistant.AssistantTestFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.web.server.ResponseStatusException;

class AssistantExecutionTests {
    AssistantTestFixture f;
    @BeforeEach void setup() { f = new AssistantTestFixture(); }
    @AfterEach void closeWorkers() { f.service.shutdown(); }
    private void status(int code, Runnable action) { assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class, failure -> assertThat(failure.getStatusCode().value()).isEqualTo(code)); }

    @Test void noUsePermissionRejectsBeforePersistenceOrProviderInvocation() {
        f.revoke("ASSISTANT.USE"); status(403, () -> f.create("Open Home"));
        assertThat(f.provider.calls.get()).isZero(); verifyNoInteractions(f.search); assertThat(f.count("assistant_run")).isZero();
    }
    @Test void hiddenActionNameCannotBypassMissingActionPermission() {
        f.revoke("ASSISTANT.SEARCH_BOOKS"); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ")));
        status(403, () -> f.create("SEARCH_BOOKS XYZ")); verifyNoInteractions(f.search); assertThat(f.count("assistant_step")).isZero(); assertThat(f.count("assistant_history")).isZero();
    }
    @Test void resourcePermissionsAreRequiredInAdditionToAssistantPermissions() {
        f.revoke("BOOKS.VIEW"); status(403, () -> f.create("Find XYZ")); assertThat(f.provider.calls.get()).isZero(); verifyNoInteractions(f.search);
    }
    @Test void aClearlyRequestedViewWithoutItsGrantFailsBeforeUnnecessaryClarificationOrSearch() {
        f.revoke("ASSISTANT.VIEW_PDF"); f.provider.decisions.add(new Decision(null, "Which title?", false));
        status(403, () -> f.create("Show a PDF")); assertThat(f.provider.calls.get()).isZero(); verifyNoInteractions(f.search);
    }
    @Test void xyzPdfSearchesRealRecordsThenOpensOnlyTheRequestedPdfAfterClaimAndAck() {
        f.results(7); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ"))); f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7)));
        f.provider.decisions.add(call("SHOW_TOPICS", Map.of("bookId", 7))); // An extra model turn would be an unrelated action.
        RunView run = f.create("Show the XYZ PDF"); Step step = f.dispatch(run);
        assertThat(run.status()).isEqualTo("RUNNING"); assertThat(step.actionKey()).isEqualTo("VIEW_PDF"); assertThat(run.history()).extracting(History::actionLabel).containsExactly("Book search completed");
        f.claim(run, step); assertThat(f.service.book(f.actor, 7, run.id(), step.id()).bookName()).isEqualTo("XYZ");
        RunView completed = f.ack(run, step);
        assertThat(completed.status()).isEqualTo("SUCCEEDED"); assertThat(f.provider.calls.get()).isEqualTo(2);
        assertThat(completed.steps()).extracting(Step::actionKey).containsExactly("SEARCH_BOOKS", "VIEW_PDF");
        assertThat(completed.history()).extracting(History::actionLabel).containsExactly("Book search completed", "PDF viewer opened");
        assertThat(completed.history()).extracting(History::actionOrder).containsExactly(1, 2);
        assertThat(f.jdbc.queryForList("SELECT CAST(arguments AS VARCHAR) AS input_snapshot FROM assistant_step").toString()).doesNotContain("RESULT_ONLY", "Never retained");
        assertThat(f.jdbc.queryForList("SELECT CAST(action_input AS VARCHAR) AS input_snapshot FROM assistant_history").toString()).doesNotContain("RESULT_ONLY", "Never retained");
        assertThat(f.jdbc.queryForObject("SELECT CAST(model_snapshot AS VARCHAR) FROM assistant_run WHERE id=?", String.class, run.id())).doesNotContain("secret", "RESULT_ONLY");
    }
    @Test void unrelatedFrontendSuggestionsAreRejectedBeforeDispatch() {
        f.provider.decisions.add(call("SHOW_TOPICS", Map.of("bookId", 7)));
        RunView run = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Show this PDF", Map.of("selectedBookId", 7)));
        assertThat(run.status()).isEqualTo("FAILED"); assertThat(run.steps()).isEmpty(); assertThat(run.history()).isEmpty();
    }
    @Test void aHomeOnlyRequestCannotExecuteAnUnrelatedBackendSearch() {
        f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ"))); RunView run = f.create("Open Home");
        assertThat(run.status()).isEqualTo("FAILED"); assertThat(run.steps()).isEmpty(); verifyNoInteractions(f.search);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Home Cooking", "Topics in Algebra"})
    void wordsInsidePdfTitlesDoNotInventAdditionalNavigationGoals(String title) {
        f.jdbc.update("UPDATE pdf_file_details SET book_name=? WHERE book_id=7", title);
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7)));
        RunView run = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Show the " + title + " PDF", Map.of("selectedBookId", 7)));
        Step step = f.dispatch(run); f.claim(run, step); RunView done = f.ack(run, step);
        assertThat(done.status()).isEqualTo("SUCCEEDED"); assertThat(f.provider.calls.get()).isEqualTo(1); assertThat(done.history()).extracting(History::actionLabel).containsExactly("PDF viewer opened");
    }
    @Test void transientResultsAndChoicesAreNotDisclosedAfterSearchActionRevocation() {
        f.results(7, 8); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ"))); f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7)));
        RunView run = f.create("Show XYZ PDF"); assertThat(run.choices()).hasSize(2); f.revoke("ASSISTANT.SEARCH_BOOKS");
        RunView restricted = f.service.get(f.actor, run.id()); assertThat(restricted.results()).isEmpty(); assertThat(restricted.choices()).isEmpty(); assertThat(restricted.history()).hasSize(1);
    }
    @Test void ambiguousBookIdsWaitForTheUsersSelectionFromActualRecords() {
        f.results(7, 8); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ")));
        RunView run = f.create("Show the XYZ PDF"); assertThat(run.status()).isEqualTo("WAITING_USER"); assertThat(run.choices()).hasSize(2); assertThat(run.steps()).hasSize(1);
        status(404, () -> f.service.continueRun(f.actor, run.id(), new ContinueRun(null, 99L)));
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 8)));
        RunView resumed = f.service.continueRun(f.actor, run.id(), new ContinueRun(null, 8L)); assertThat(f.dispatch(resumed).arguments()).containsEntry("bookId", 8);
    }
    @Test void noMatchesWaitForRefinementInsteadOfClaimingSuccess() {
        f.results(); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ"))); RunView run = f.create("Show the XYZ PDF");
        assertThat(run.status()).isEqualTo("WAITING_USER"); assertThat(run.message()).contains("No matching books"); assertThat(f.provider.calls.get()).isEqualTo(1);
        f.results(7); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ corrected"))); f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7)));
        assertThat(f.dispatch(f.service.continueRun(f.actor, run.id(), new ContinueRun("The title is XYZ corrected", null))).actionKey()).isEqualTo("VIEW_PDF");
    }
    @Test void aValidButInventedBookIdIsNeverDispatched() {
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7))); RunView run = f.create("Show the XYZ PDF"); assertThat(run.status()).isEqualTo("FAILED"); assertThat(run.steps()).isEmpty();
    }
    @Test void crossTenantContextIsRejectedBeforeProviderInvocation() {
        status(404, () -> f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Show this PDF", Map.of("selectedBookId", 99)))); assertThat(f.provider.calls.get()).isZero();
    }
    @Test void missingInputsWaitWithoutInventingAnAction() {
        f.provider.decisions.add(new Decision(null, "Which book?", false)); RunView run = f.create("Show a PDF"); assertThat(run.status()).isEqualTo("WAITING_USER"); assertThat(run.steps()).isEmpty();
    }
    @Test void duplicateRequestReturnsTheExistingRunEvenAfterModelDisableAndRejectsInconsistentReuse() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); CreateRun request = new CreateRun(UUID.randomUUID().toString(), "Open Home", Map.of("page", "/"));
        RunView run = f.service.create(f.actor, request); f.jdbc.update("UPDATE ai_model_config SET enabled=FALSE");
        assertThat(f.service.create(f.actor, request).id()).isEqualTo(run.id()); assertThat(f.provider.calls.get()).isEqualTo(1);
        status(409, () -> f.service.create(f.actor, new CreateRun(request.requestKey(), "Different input", Map.of("page", "/")))); assertThat(f.count("assistant_run")).isEqualTo(1);
    }
    @Test void numericContextRemainsIdempotentAcrossJsonRoundTrips() {
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7))); CreateRun request = new CreateRun(UUID.randomUUID().toString(), "Show this PDF", Map.of("selectedBookId", 7L));
        RunView run = f.service.create(f.actor, request); assertThat(f.service.create(f.actor, request).id()).isEqualTo(run.id()); assertThat(f.provider.calls.get()).isEqualTo(1);
    }
    @Test void claimMustMatchTheActionAndCannotBeRepeatedWhileAckIsIdempotent() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); Step step = f.dispatch(run);
        status(409, () -> f.ack(run, step)); status(409, () -> f.service.claim(f.actor, run.id(), step.id(), new StepIdentity("SHOW_TOPICS", 1)));
        f.claim(run, step); status(409, () -> f.claim(run, step)); assertThat(f.ack(run, step).status()).isEqualTo("SUCCEEDED");
        assertThat(f.ack(run, step).history()).hasSize(1); assertThat(f.provider.calls.get()).isEqualTo(1); assertThat(f.jdbc.queryForObject("SELECT action_input FROM assistant_history", Object.class)).isNull();
    }
    @Test void lookupIsBoundToTheMatchingClaimedStepAndFreshActionAccess() {
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7))); RunView run = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Show this PDF", Map.of("selectedBookId", 7))); Step step = f.dispatch(run);
        status(409, () -> f.service.book(f.actor, 7, run.id(), step.id())); f.claim(run, step); status(409, () -> f.service.book(f.actor, 8, run.id(), step.id()));
        f.revoke("ASSISTANT.VIEW_PDF"); status(403, () -> f.service.book(f.actor, 7, run.id(), step.id())); assertThat(f.count("assistant_history")).isZero();
    }
    @Test void actionRevocationOrDisableBeforeClaimPreventsDispatchAndSuccessHistory() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); Step step = f.dispatch(run); f.revoke("ASSISTANT.OPEN_HOME");
        status(403, () -> f.claim(run, step)); status(403, () -> f.ack(run, step)); assertThat(f.count("assistant_history")).isZero();
    }
    @Test void disabledActionCannotBeClaimedAfterBeingAdvertised() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); Step step = f.dispatch(run); f.jdbc.update("UPDATE assistant_action SET enabled=FALSE WHERE action_key='OPEN_HOME'"); status(409, () -> f.claim(run, step));
    }
    @Test void crossUserAndTenantOperationsStayPrivateEvenForSuperUsers() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); Step step = f.dispatch(run); f.jdbc.update("UPDATE roles SET role_code='SUPER_USER',is_system=TRUE WHERE tenant_id=?", f.foreign.tenantId());
        status(404, () -> f.service.get(f.foreign, run.id())); status(404, () -> f.service.claim(f.foreign, run.id(), step.id(), new StepIdentity(step.actionKey(), 1)));
        status(404, () -> f.service.acknowledge(f.foreign, run.id(), step.id(), new Acknowledgment(step.actionKey(), 1, "SUCCEEDED"))); status(404, () -> f.service.cancel(f.foreign, run.id()));
        status(404, () -> f.service.continueRun(f.foreign, run.id(), new ContinueRun("input", null)));
    }
    @Test void restrictedInputIsRejectedBeforeProviderOnCreateAndContinue() {
        status(400, () -> f.create("Explain PHISHING")); assertThat(f.provider.calls.get()).isZero(); verifyNoInteractions(f.search);
        f.provider.decisions.add(new Decision(null, "Which book?", false)); RunView run = f.create("Show a PDF"); status(400, () -> f.service.continueRun(f.actor, run.id(), new ContinueRun("MALWARE", null))); assertThat(f.provider.calls.get()).isEqualTo(1);
    }
    @Test void restrictedModelArgumentsNeverReachTheBusinessHandler() {
        f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "phishing"))); RunView run = f.create("Find a title"); assertThat(run.status()).isEqualTo("FAILED"); verifyNoInteractions(f.search); assertThat(run.steps()).isEmpty();
    }
    @Test void failedAckRecordsNoSuccessAndCannotBeReplacedWithALateSuccess() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); Step step = f.dispatch(run); f.claim(run, step);
        RunView failed = f.service.acknowledge(f.actor, run.id(), step.id(), new Acknowledgment("OPEN_HOME", 1, "FAILED")); assertThat(failed.status()).isEqualTo("FAILED"); assertThat(failed.history()).isEmpty(); status(409, () -> f.ack(run, step));
    }
    @Test void duplicateConcurrentAcksAppendOneCompletionWithoutAnotherProviderTurn() throws Exception {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); Step step = f.dispatch(run); f.claim(run, step);
        try (var pool = Executors.newFixedThreadPool(2)) { var one = pool.submit(() -> f.ack(run, step)); var two = pool.submit(() -> f.ack(run, step)); assertThat(one.get(15, TimeUnit.SECONDS).status()).isEqualTo("SUCCEEDED"); assertThat(two.get(15, TimeUnit.SECONDS).status()).isEqualTo("SUCCEEDED"); }
        assertThat(f.count("assistant_history")).isEqualTo(1); assertThat(f.provider.calls.get()).isEqualTo(1);
    }
    @Test void cancellationFencesAnInFlightProviderBeforeAnyLateDispatch() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); f.provider.handler = () -> { entered.countDown(); await(release); return call("OPEN_HOME", Map.of()); };
        try (var pool = Executors.newSingleThreadExecutor()) { var pending = pool.submit(() -> f.create("Open Home")); assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue(); long id = f.jdbc.queryForObject("SELECT id FROM assistant_run", Long.class); assertThat(f.service.cancel(f.actor, id).status()).isEqualTo("CANCELLED"); release.countDown(); assertThat(pending.get(15, TimeUnit.SECONDS).status()).isEqualTo("CANCELLED"); assertThat(f.count("assistant_step")).isZero(); } finally { release.countDown(); }
    }
    @Test void aConcurrentRetryDoesNotInvokeTheProviderTwice() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); f.provider.handler = () -> { entered.countDown(); await(release); return call("OPEN_HOME", Map.of()); };
        CreateRun input = new CreateRun(UUID.randomUUID().toString(), "Open Home", Map.of("page", "/"));
        try (var pool = Executors.newSingleThreadExecutor()) { var pending = pool.submit(() -> f.service.create(f.actor, input)); assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue(); assertThat(f.service.create(f.actor, input).status()).isEqualTo("RUNNING"); assertThat(f.provider.calls.get()).isEqualTo(1); release.countDown(); assertThat(pending.get(15, TimeUnit.SECONDS).steps()).hasSize(1); } finally { release.countDown(); }
    }
    @Test void retryBetweenReservationCommitAndRuntimePublicationDoesNotFailTheOriginalRun() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var observed = spy(f.repository);
        doAnswer(call -> { Creation reserved = (Creation) call.callRealMethod(); entered.countDown(); await(release); return reserved; })
                .when(observed).reserve(anyLong(), anyLong(), anyString(), anyString(), anyMap(), any(ModelConfig.class));
        var coordinated = new AssistantService(observed, f.access, f.handlers, f.providers, new AssistantInputPolicy("malware,phishing"));
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); CreateRun input = new CreateRun(UUID.randomUUID().toString(), "Open Home", Map.of("page", "/"));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = pool.submit(() -> coordinated.create(f.actor, input)); assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinated.create(f.actor, input).status()).isEqualTo("PENDING"); release.countDown();
            assertThat(pending.get(15, TimeUnit.SECONDS).steps()).hasSize(1); assertThat(f.provider.calls.get()).isEqualTo(1);
        } finally { release.countDown(); }
    }
    @Test void revocationAfterPlanningStillPreventsTheActualBackendServiceCall() {
        var observed = spy(f.repository);
        doAnswer(call -> { Step step = (Step) call.callRealMethod(); f.revoke("ASSISTANT.SEARCH_BOOKS"); return step; }).when(observed).plan(any(Run.class), any(Action.class), any(Call.class));
        var coordinated = new AssistantService(observed, f.access, f.handlers, f.providers, new AssistantInputPolicy("malware,phishing"));
        f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ")));
        status(403, () -> coordinated.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Find XYZ", Map.of())));
        verifyNoInteractions(f.search); assertThat(f.count("assistant_history")).isZero();
    }
    @Test void metadataDisableAfterPlanningStillPreventsTheBackendServiceCall() {
        var observed = spy(f.repository);
        doAnswer(call -> { Step step = (Step) call.callRealMethod(); f.jdbc.update("UPDATE assistant_action SET enabled=FALSE WHERE action_key='SEARCH_BOOKS'"); return step; }).when(observed).plan(any(Run.class), any(Action.class), any(Call.class));
        var coordinated = new AssistantService(observed, f.access, f.handlers, f.providers, new AssistantInputPolicy("malware,phishing"));
        f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ")));
        assertThat(coordinated.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Find XYZ", Map.of())).status()).isEqualTo("FAILED");
        verifyNoInteractions(f.search); assertThat(f.count("assistant_history")).isZero();
    }
    @Test void missingAckStatusIsBadInputRatherThanAnInternalError() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); Step step = f.dispatch(run); f.claim(run, step);
        status(400, () -> f.service.acknowledge(f.actor, run.id(), step.id(), new Acknowledgment(step.actionKey(), step.actionVersion(), null))); assertThat(f.count("assistant_history")).isZero();
    }
    @Test void unknownRuntimeNeverCorruptsAnotherInstancesActiveRunOrReplaysItsAction() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); RunView run = f.create("Open Home"); var restarted = new AssistantService(f.repository, f.access, f.handlers, f.providers, new AssistantInputPolicy("malware,phishing"));
        RunView unknown = restarted.get(f.actor, run.id()); assertThat(unknown.status()).isEqualTo("RUNNING"); assertThat(unknown.steps().getFirst().status()).isEqualTo("DISPATCHED"); assertThat(unknown.history()).isEmpty(); assertThat(f.provider.calls.get()).isEqualTo(1);
        Step step = f.dispatch(run); status(409, () -> restarted.claim(f.actor, run.id(), step.id(), new StepIdentity(step.actionKey(), step.actionVersion())));
        assertThat(f.service.get(f.actor, run.id()).status()).isEqualTo("RUNNING");
    }
    @Test void actionMetadataIsRevalidatedInsideThePlanningTransaction() {
        var created = f.repository.reserve(f.actor.userId(), f.actor.tenantId(), UUID.randomUUID().toString(), "Open Home", Map.of(), f.repository.configured()); Run run = f.repository.start(created.run()); Action action = f.repository.action("OPEN_HOME", 1);
        f.jdbc.update("UPDATE assistant_action SET description='Changed unused definition' WHERE action_key='OPEN_HOME'"); status(409, () -> f.repository.plan(run, action, new Call("OPEN_HOME", 1, Map.of(), null))); assertThat(f.repository.steps(run)).isEmpty();
    }
    @Test void usedVersionsAreImmutableButDisablingRemainsAvailable() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); f.create("Open Home"); f.superUser(); Action action = f.repository.action("OPEN_HOME", 1);
        status(409, () -> f.service.saveAction(f.actor, "OPEN_HOME", 1, new ActionInput("Changed", action.inputSchema(), action.executor(), action.handlerKey(), action.permissionKey(), true)));
        assertThat(f.service.saveAction(f.actor, "OPEN_HOME", 1, new ActionInput(action.description(), action.inputSchema(), action.executor(), action.handlerKey(), action.permissionKey(), false)).enabled()).isFalse();
    }
    @Test void registeredContractsStayImmutableAfterTheirLastRunReferenceIsPurged() {
        f.provider.decisions.add(call("OPEN_HOME", Map.of())); f.create("Open Home");
        f.jdbc.update("DELETE FROM assistant_step"); f.jdbc.update("DELETE FROM assistant_run");
        Action action = f.repository.action("OPEN_HOME", 1);
        status(409, () -> f.repository.saveAction("OPEN_HOME", 1, new ActionInput("Changed after purge", action.inputSchema(), action.executor(), action.handlerKey(), action.permissionKey(), true)));
    }
    @Test void ordinaryUsersCannotManageModelsEvenWithAnAssignedManagePermission() {
        f.jdbc.update("INSERT INTO role_permissions SELECT ?,?,permission_id,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM permissions WHERE permission_code='ASSISTANT.MANAGE'", f.actor.tenantId(), f.role); status(403, () -> f.service.models(f.actor)); status(403, () -> f.service.verifyModel(f.actor, "default", new VerifyInput(true)));
    }
    @Test void changedModelSettingsRequireActualAdapterVerificationBeforeEnabling() {
        f.superUser(); ModelConfig old = f.repository.configured(); ModelInput changed = new ModelInput(old.provider(), old.adapterKey(), "different-model", old.baseUrl(), null, old.toolMode(), Map.of(), true);
        status(409, () -> f.service.saveModel(f.actor, "default", changed));
        assertThat(f.service.saveModel(f.actor, "default", new ModelInput(changed.provider(), changed.adapterKey(), changed.modelName(), changed.baseUrl(), null, changed.toolMode(), Map.of(), false)).enabled()).isFalse();
        assertThat(f.service.verifyModel(f.actor, "default", new VerifyInput(true)).enabled()).isTrue(); assertThat(f.provider.verifications.get()).isEqualTo(1);
    }
}
