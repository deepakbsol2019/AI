package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

/** Request wording must not let a selected book add an unrelated application action. */
class AssistantScopeTests {
    private AssistantScope scope(String request, boolean selected) {
        return AssistantScope.of(new Run(1, UUID.randomUUID().toString(), 2, 3, 4, Map.of(),
                request, selected ? Map.of("page", "/", "selectedBookId", 7L) : Map.of("page", "/"), "RUNNING"));
    }

    private Action action(String key) {
        return new Action(key, 1, key, Map.of(), "SEARCH_BOOKS".equals(key) ? "BACKEND" : "FRONTEND",
                "registered.handler", "ASSISTANT." + key, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Open Home", "Show the Home page", "Go back to Home", "Please return to Home"})
    void aSelectedBookDoesNotTurnHomeNavigationIntoPdfOpening(String request) {
        AssistantScope scope = scope(request, true);
        assertThat(scope.requiredActions()).containsExactly("OPEN_HOME");
        assertThatCode(() -> scope.check(action("OPEN_HOME"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> scope.check(action("VIEW_PDF"))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> scope.check(action("SEARCH_BOOKS"))).isInstanceOf(ResponseStatusException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Show topics", "Show this book's table of contents", "View book topics", "Show the Java book topics"})
    void topicRequestsWithSelectedBookRequireOnlyTopics(String request) {
        AssistantScope scope = scope(request, true);
        assertThat(scope.requiredActions()).containsExactly("SHOW_TOPICS");
        assertThatCode(() -> scope.check(action("SHOW_TOPICS"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> scope.check(action("VIEW_PDF"))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> scope.check(action("OPEN_BOOK"))).isInstanceOf(ResponseStatusException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Search for Java books", "Find Java books", "List Java books", "Show me Java books", "Show matching books",
            "Search for the Open book", "Find the Java PDF", "Please search for Topics in Algebra PDF"})
    void aSelectedBookDoesNotPromoteSearchResultsIntoNavigation(String request) {
        AssistantScope scope = scope(request, true);
        assertThat(scope.requiredActions()).isEmpty();
        assertThatCode(() -> scope.check(action("SEARCH_BOOKS"))).doesNotThrowAnyException();
        for (String key : List.of("OPEN_HOME", "OPEN_BOOK", "VIEW_PDF", "SHOW_TOPICS"))
            assertThatThrownBy(() -> scope.check(action(key))).as(request + " must not dispatch " + key)
                    .isInstanceOf(ResponseStatusException.class);
        assertThat(scope.requiredViewsComplete(List.of())).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"I want to view the Java book", "Open the Java book", "Show the Java book", "Read the Java book",
            "Show the Home Cooking PDF", "Open the Home Cooking book", "View the Topics in Algebra PDF", "Show the Topics in Algebra book"})
    void normalBookViewingAndTitleWordsRequireThePdfOnly(String request) {
        for (boolean selected : List.of(false, true)) {
            AssistantScope scope = scope(request, selected);
            assertThat(scope.requiredActions()).as(request).containsExactly("VIEW_PDF");
            assertThatCode(() -> scope.check(action("VIEW_PDF"))).doesNotThrowAnyException();
            assertThatThrownBy(() -> scope.check(action("OPEN_HOME"))).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> scope.check(action("SHOW_TOPICS"))).isInstanceOf(ResponseStatusException.class);
            assertThat(scope.requiredViewsComplete(List.of())).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Open this book", "View the selected book", "Read it", "Show this PDF"})
    void deicticRequestsCanUseTheActualSelectedBook(String request) {
        assertThat(scope(request, true).requiredActions()).containsExactly("VIEW_PDF");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Show book details", "Open the Java book details", "View details for the selected book",
            "Show details for the Java PDF", "Show the Home Cooking book details"})
    void explicitDetailsRequestsDoNotOpenThePdf(String request) {
        AssistantScope scope = scope(request, true);
        assertThat(scope.requiredActions()).as(request).containsExactly("OPEN_BOOK");
        assertThatCode(() -> scope.check(action("OPEN_BOOK"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> scope.check(action("VIEW_PDF"))).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void separatelyRequestedTopicsRemainRequiredAfterPdfCompletion() {
        AssistantScope scope = scope("Open the Java PDF and show its topics", true);
        assertThat(scope.requiredActions()).isEqualTo(Set.of("VIEW_PDF", "SHOW_TOPICS"));
        Step pdf = new Step(11, 1, 1, "VIEW_PDF", 1, "FRONTEND", Map.of("bookId", 7), null, "SUCCEEDED");
        Step topics = new Step(12, 1, 2, "SHOW_TOPICS", 1, "FRONTEND", Map.of("bookId", 7), null, "SUCCEEDED");
        assertThat(scope.completedByFrontend(List.of(pdf))).isFalse();
        assertThat(scope.completedByFrontend(List.of(pdf, topics))).isTrue();
    }
}
