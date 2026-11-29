package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import static com.book.assistant.AssistantTestFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.book.dto.BookSearchResponse;
import com.book.user.security.TenantContext;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import org.junit.jupiter.api.*;

/** Real migration/ACL/transaction tests with deliberately gated provider and search I/O. */
class AssistantProgressTests {
    AssistantTestFixture f;
    @BeforeEach void setup() { f = new AssistantTestFixture(); }
    @AfterEach void shutdown() { f.service.shutdown(); }

    @Test void backgroundRunPublishesRealNonBlockingProgressAndCarriesTrustedTenantScope() throws Exception {
        var planning = new CountDownLatch(1); var allowPlan = new CountDownLatch(1);
        var searching = new CountDownLatch(1); var allowSearch = new CountDownLatch(1);
        var selectingAction = new CountDownLatch(1); var allowAction = new CountDownLatch(1);
        f.provider.handler = () -> {
            if (f.provider.calls.get() == 1) { planning.countDown(); await(allowPlan); return call("SEARCH_BOOKS", Map.of("query", "XYZ")); }
            selectingAction.countDown(); await(allowAction); return call("VIEW_PDF", Map.of("bookId", 7));
        };
        var book = new BookSearchResponse.BookResult(7L, "Actual match", "Test", "Author", "Never retained", 12, null, null, null, null, 0, List.of());
        when(f.search.searchBooks(any())).thenAnswer(invocation -> {
            assertThat(TenantContext.requireTenantId()).isEqualTo(f.actor.tenantId());
            assertThat(TenantContext.requireUserId()).isEqualTo(f.actor.userId());
            assertThat(TenantContext.isSuperUser()).isFalse();
            searching.countDown(); await(allowSearch);
            return new BookSearchResponse(List.of(book), 0, 20, 1, 1);
        });
        CreateRun request = new CreateRun(UUID.randomUUID().toString(), "Show XYZ PDF", Map.of("page", "/", "pageTitle", "Home", "activeTab", "books"));
        try (var previous = TenantContext.use(f.foreign.tenantId(), f.foreign.userId(), true)) {
            RunView accepted = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> f.service.create(f.actor, request, true));
            assertThat(planning.await(5, TimeUnit.SECONDS)).isTrue();
            RunView waitingOnProvider = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> f.service.get(f.actor, accepted.id()));
            assertThat(waitingOnProvider.processing()).isTrue();
            assertThat(waitingOnProvider.progress()).extracting(Progress::code).containsExactly("ACCEPTED", "PLANNING");
            assertThat(waitingOnProvider.steps()).isEmpty();
            assertThat(f.service.create(f.actor, request, true).id()).isEqualTo(accepted.id());
            assertThat(f.provider.calls.get()).isEqualTo(1);
            allowPlan.countDown(); assertThat(searching.await(5, TimeUnit.SECONDS)).isTrue();
            RunView actualSearch = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> f.service.get(f.actor, accepted.id()));
            assertThat(actualSearch.progress()).extracting(Progress::code).contains("SEARCHING").doesNotContain("RESULTS_FOUND", "COMPLETED");
            assertThat(actualSearch.history()).isEmpty();
            allowSearch.countDown(); assertThat(selectingAction.await(5, TimeUnit.SECONDS)).isTrue();
            RunView found = f.service.get(f.actor, accepted.id());
            assertThat(found.results()).extracting(BookChoice::bookId).containsExactly(7L);
            assertThat(found.progress()).extracting(Progress::code).contains("RESULTS_FOUND").doesNotContain("OPENING_VIEWER", "VIEW_OPENED");
            assertThat(found.progress()).extracting(Progress::message).contains("Found 1 matching book.");
            allowAction.countDown(); RunView ready = awaitView(accepted.id(), value -> !value.processing() && value.steps().size() == 2);
            Step step = f.dispatch(ready); RunView claimed = f.claim(ready, step);
            assertThat(claimed.progress()).extracting(Progress::code).contains("OPENING_VIEWER").doesNotContain("VIEW_OPENED");
            RunView complete = f.service.acknowledge(f.actor, ready.id(), step.id(), new Acknowledgment("VIEW_PDF", 1, "SUCCEEDED"), true);
            assertThat(complete.status()).isEqualTo("SUCCEEDED");
            assertThat(complete.progress()).extracting(Progress::code).endsWith("VIEW_OPENED", "COMPLETED");
            assertThat(complete.progress()).extracting(Progress::sequence).doesNotHaveDuplicates().isSorted();
            assertThat(TenantContext.requireTenantId()).isEqualTo(f.foreign.tenantId());
            assertThat(TenantContext.isSuperUser()).isTrue();
            assertThat(f.jdbc.queryForObject("SELECT CAST(ui_context AS VARCHAR) FROM assistant_run WHERE id=?", String.class, accepted.id())).contains("activeTab", "pageTitle").doesNotContain("Actual match", "SEARCHING", "RESULTS_FOUND");
        } finally { allowPlan.countDown(); allowSearch.countDown(); allowAction.countDown(); }
        assertThat(TenantContext.currentTenantId()).isNull();
    }

    @Test void multipleActualMatchesPauseBeforeAnotherModelTurnAndAsyncSelectionCannotReplay() throws Exception {
        f.results(7, 8); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ")));
        RunView accepted = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Show XYZ PDF", Map.of()), true);
        RunView waiting = awaitView(accepted.id(), value -> "WAITING_USER".equals(value.status()));
        assertThat(waiting.choices()).extracting(BookChoice::bookId).containsExactly(7L, 8L);
        assertThat(waiting.progress()).extracting(Progress::code).endsWith("RESULTS_FOUND", "WAITING_SELECTION");
        assertThat(f.provider.calls.get()).isEqualTo(1);
        var planning = new CountDownLatch(1); var release = new CountDownLatch(1);
        f.provider.handler = () -> { planning.countDown(); await(release); return call("VIEW_PDF", Map.of("bookId", 8)); };
        try {
            RunView resumed = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> f.service.continueRun(f.actor, accepted.id(), new ContinueRun(null, 8L), true));
            assertThat(resumed.status()).isEqualTo("RUNNING"); assertThat(planning.await(5, TimeUnit.SECONDS)).isTrue();
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThatThrownBy(() -> f.service.continueRun(f.actor, accepted.id(), new ContinueRun(null, 8L), true)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class));
            release.countDown(); RunView ready = awaitView(accepted.id(), value -> !value.processing() && value.steps().size() == 2);
            Step step = f.dispatch(ready); assertThat(step.arguments()).containsEntry("bookId", 8); f.claim(ready, step);
            Acknowledgment ack = new Acknowledgment("VIEW_PDF", 1, "SUCCEEDED");
            f.service.acknowledge(f.actor, ready.id(), step.id(), ack, true);
            RunView duplicate = f.service.acknowledge(f.actor, ready.id(), step.id(), ack, true);
            assertThat(duplicate.history()).hasSize(2); assertThat(f.provider.calls.get()).isEqualTo(2);
            assertThat(duplicate.progress()).filteredOn(event -> "VIEW_OPENED".equals(event.code())).hasSize(1);
        } finally { release.countDown(); }
    }

    @Test void noMatchesPublishUsefulNextStepsWithoutAnInventedViewer() throws Exception {
        f.results(); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "Missing")));
        RunView accepted = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Show Missing PDF", Map.of()), true);
        RunView empty = awaitView(accepted.id(), value -> "WAITING_USER".equals(value.status()));
        assertThat(empty.message()).contains("No matching books", "title or author", "upload");
        assertThat(empty.results()).isEmpty(); assertThat(empty.choices()).isEmpty();
        assertThat(empty.progress()).extracting(Progress::code).endsWith("NO_RESULTS").doesNotContain("RESULTS_FOUND", "OPENING_VIEWER", "VIEW_OPENED");
        assertThat(empty.steps()).extracting(Step::actionKey).containsExactly("SEARCH_BOOKS");
    }

    @Test void shutdownInterruptsBackgroundWorkAndNeverPublishesALateAction() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        f.provider.handler = () -> { entered.countDown(); await(release); return call("OPEN_HOME", Map.of()); };
        try {
            RunView accepted = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Open Home", Map.of()), true);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue(); f.service.shutdown();
            RunView failed = awaitView(accepted.id(), value -> "FAILED".equals(value.status()));
            assertThat(failed.steps()).isEmpty(); assertThat(failed.progress()).extracting(Progress::code).endsWith("FAILED");
        } finally { release.countDown(); }
    }

    @Test void asyncAcknowledgmentContinuesACompositeGoalOnceAndRetriesStayNonBlocking() throws Exception {
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7)));
        RunView initial = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(), "Show this PDF and then open Home", Map.of("selectedBookId", 7)), true);
        RunView ready = awaitView(initial.id(), value -> !value.processing() && value.steps().size() == 1);
        Step pdf = f.dispatch(ready); f.claim(ready, pdf);
        var planning = new CountDownLatch(1); var release = new CountDownLatch(1);
        f.provider.handler = () -> { planning.countDown(); await(release); return call("OPEN_HOME", Map.of()); };
        Acknowledgment ack = new Acknowledgment("VIEW_PDF", 1, "SUCCEEDED");
        try {
            RunView continuing = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> f.service.acknowledge(f.actor, initial.id(), pdf.id(), ack, true));
            assertThat(continuing.status()).isEqualTo("RUNNING"); assertThat(planning.await(5, TimeUnit.SECONDS)).isTrue();
            RunView retried = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> f.service.acknowledge(f.actor, initial.id(), pdf.id(), ack, true));
            assertThat(retried.history()).hasSize(1); assertThat(retried.processing()).isTrue(); assertThat(f.provider.calls.get()).isEqualTo(2);
            release.countDown(); RunView homeReady = awaitView(initial.id(), value -> !value.processing() && value.steps().size() == 2);
            Step home = f.dispatch(homeReady); assertThat(home.actionKey()).isEqualTo("OPEN_HOME"); f.claim(homeReady, home);
            RunView complete = f.service.acknowledge(f.actor, initial.id(), home.id(), new Acknowledgment("OPEN_HOME", 1, "SUCCEEDED"), true);
            assertThat(complete.status()).isEqualTo("SUCCEEDED"); assertThat(complete.history()).hasSize(2);
        } finally { release.countDown(); }
    }

    @Test void rejectedContinuationCannotChangeTheBookResolvedForAnExecutingRun() {
        f.results(7, 8); f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "XYZ")));
        RunView waiting = f.create("Show XYZ PDF and show book topics");
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 8)));
        RunView ready = f.service.continueRun(f.actor, waiting.id(), new ContinueRun(null, 8L));
        assertThatThrownBy(() -> f.service.continueRun(f.actor, ready.id(), new ContinueRun(null, 7L)))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        f.provider.decisions.add(call("SHOW_TOPICS", Map.of("bookId", 8)));
        Step pdf = f.dispatch(ready); f.claim(ready, pdf); RunView topicsReady = f.ack(ready, pdf);
        assertThat(topicsReady.status()).isEqualTo("RUNNING");
        assertThat(f.dispatch(topicsReady).actionKey()).isEqualTo("SHOW_TOPICS");
        assertThat(f.dispatch(topicsReady).arguments()).containsEntry("bookId", 8);
    }

    private RunView awaitView(long id, Predicate<RunView> condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10); RunView view;
        do {
            view = f.service.get(f.actor, id);
            if (condition.test(view)) return view;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("Assistant did not reach the expected state: " + view); return view;
    }
}
