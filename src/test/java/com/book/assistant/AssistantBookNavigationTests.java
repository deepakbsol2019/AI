package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import static com.book.assistant.AssistantTestFixture.*;
import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** User-facing book wording must dispatch the actual reader, not stop at details. */
class AssistantBookNavigationTests {
    @ParameterizedTest
    @ValueSource(strings = {"I want to view the Java book", "Open the Java book", "Show the Java book", "I want to read the Java book"})
    void aBookViewRequestRequiresThePdfViewer(String request) {
        var f = new AssistantTestFixture();
        f.results(7);
        f.provider.decisions.add(call("SEARCH_BOOKS", Map.of("query", "Java")));
        f.provider.decisions.add(call("VIEW_PDF", Map.of("bookId", 7)));
        RunView run = f.create(request);
        Step step = f.dispatch(run);
        assertThat(step.actionKey()).isEqualTo("VIEW_PDF");
        f.claim(run, step);
        assertThat(f.ack(run, step).history()).extracting(History::actionLabel)
                .containsExactly("Book search completed", "PDF viewer opened");
    }

    @Test void openingOnlyDetailsCannotSatisfyARequestedBookViewer() {
        var f = new AssistantTestFixture();
        f.provider.decisions.add(call("OPEN_BOOK", Map.of("bookId", 7)));
        RunView run = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(),
                "I want to view the Java book", Map.of("selectedBookId", 7)));
        assertThat(run.status()).isEqualTo("FAILED");
        assertThat(run.steps()).isEmpty();
        assertThat(run.history()).isEmpty();
    }

    @Test void explicitlyRequestedBookDetailsStillUseTheDetailsView() {
        var f = new AssistantTestFixture();
        f.provider.decisions.add(call("OPEN_BOOK", Map.of("bookId", 7)));
        RunView run = f.service.create(f.actor, new CreateRun(UUID.randomUUID().toString(),
                "Show book details", Map.of("selectedBookId", 7)));
        Step step = f.dispatch(run);
        assertThat(step.actionKey()).isEqualTo("OPEN_BOOK");
        f.claim(run, step);
        assertThat(f.ack(run, step).status()).isEqualTo("SUCCEEDED");
    }
}
