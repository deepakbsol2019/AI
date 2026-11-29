package com.book.ai;

import static org.assertj.core.api.Assertions.*;

import com.book.ai.service.impl.ToolConfirmationServiceImpl;
import com.book.user.security.UserPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class ToolConfirmationServiceTests {
    private final MutableClock clock = new MutableClock();
    private final ToolConfirmationServiceImpl confirmations = new ToolConfirmationServiceImpl(clock,JsonMapper.builder().build());
    private final UserPrincipal actor = actor(11,1);
    private final Map<String,Object> arguments = Map.of("bookId",7,"name","New title");

    @Test void bindsReviewToTheExactUserTenantPageRevisionToolAndArguments() {
        var review = confirmations.issue(actor,4,2,"updateBookMetadata",arguments);
        assertConflict(() -> confirmations.consume(actor(12,1),4,2,review.tool(),arguments,review.token()));
        assertConflict(() -> confirmations.consume(actor(11,2),4,2,review.tool(),arguments,review.token()));
        assertConflict(() -> confirmations.consume(actor,5,2,review.tool(),arguments,review.token()));
        assertConflict(() -> confirmations.consume(actor,4,3,review.tool(),arguments,review.token()));
        assertConflict(() -> confirmations.consume(actor,4,2,"deletePdf",arguments,review.token()));
        assertConflict(() -> confirmations.consume(actor,4,2,review.tool(),Map.of("bookId",8,"name","New title"),review.token()));
        // A mismatched attempt cannot silently alter or consume the exact action the user reviewed.
        assertThatCode(() -> confirmations.consume(actor,4,2,review.tool(),arguments,review.token())).doesNotThrowAnyException();
    }

    @Test void deletionPhraseMustBeEnteredSeparatelyFromModelArguments() {
        var review=confirmations.issue(actor,4,2,"hardDeleteManagedUser",arguments,"Permanent deletion affects this scope.","DELETE USER 7");
        assertThat(review.requiredPhrase()).isEqualTo("DELETE USER 7");
        assertThatThrownBy(()->confirmations.consume(actor,4,2,review.tool(),arguments,review.token(),null)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->confirmations.consume(actor,4,2,review.tool(),arguments,review.token(),"DELETE USER 8")).isInstanceOf(ResponseStatusException.class);
        assertThatCode(()->confirmations.consume(actor,4,2,review.tool(),arguments,review.token(),"DELETE USER 7")).doesNotThrowAnyException();
        assertConflict(()->confirmations.consume(actor,4,2,review.tool(),arguments,review.token(),"DELETE USER 7"));
    }

    @Test void aConsumedReviewCannotBeReplayed() {
        var review = confirmations.issue(actor,4,2,"updateBookMetadata",arguments);
        confirmations.consume(actor,4,2,review.tool(),arguments,review.token());
        assertConflict(() -> confirmations.consume(actor,4,2,review.tool(),arguments,review.token()));
        assertConflict(() -> confirmations.consume(actor,4,2,review.tool(),arguments,null));
        assertConflict(() -> confirmations.consume(actor,4,2,review.tool(),arguments,"invented-by-model"));
    }

    @Test void expiresAfterFiveMinutesWithoutDependingOnWallClockSleeps() {
        var usable = confirmations.issue(actor,4,2,"updateBookMetadata",arguments);
        var expiring = confirmations.issue(actor,4,2,"updateBookMetadata",arguments);
        clock.advanceSeconds(299);
        assertThatCode(() -> confirmations.consume(actor,4,2,usable.tool(),arguments,usable.token())).doesNotThrowAnyException();
        clock.advanceSeconds(1);
        assertConflict(() -> confirmations.consume(actor,4,2,expiring.tool(),arguments,expiring.token()));
        var fresh = confirmations.issue(actor,4,2,"updateBookMetadata",arguments);
        assertThatCode(() -> confirmations.consume(actor,4,2,fresh.tool(),arguments,fresh.token())).doesNotThrowAnyException();
    }

    @Test void canonicalizesNestedObjectOrderWhilePreservingListOrderAndExactValues() {
        var nested = new LinkedHashMap<String,Object>(); nested.put("version",2); nested.put("name","Title");
        var original = new LinkedHashMap<String,Object>(); original.put("bookId",7); original.put("changes",nested); original.put("topicIds",List.of(9,3));
        var review = confirmations.issue(actor,4,2,"changeTopics",original);
        assertConflict(() -> confirmations.consume(actor,4,2,review.tool(),Map.of("topicIds",List.of(3,9),"changes",nested,"bookId",7),review.token()));
        var reorderedNested = new LinkedHashMap<String,Object>(); reorderedNested.put("name","Title"); reorderedNested.put("version",2);
        var reordered = new LinkedHashMap<String,Object>(); reordered.put("topicIds",List.of(9,3)); reordered.put("changes",reorderedNested); reordered.put("bookId",7);
        assertThatCode(() -> confirmations.consume(actor,4,2,review.tool(),reordered,review.token())).doesNotThrowAnyException();
    }

    @Test void reviewIncludesTheExactNullableOptionalArgumentsInsteadOfFailingBeforeConfirmation() {
        var nullable = new LinkedHashMap<String,Object>(); nullable.put("bookId",7); nullable.put("description",null);
        var review = confirmations.issue(actor,4,2,"updateBookMetadata",nullable);
        assertThat(review.arguments()).containsEntry("bookId",7).containsKey("description");
        assertThat(review.arguments().get("description")).isNull();
        assertThat(review.summary()).contains("updateBookMetadata","description","null");
        assertThatCode(() -> confirmations.consume(actor,4,2,review.tool(),nullable,review.token())).doesNotThrowAnyException();
    }

    @Test void independentlyIssuedReviewsHaveDifferentTokensAndRemainSeparate() {
        var first = confirmations.issue(actor,4,2,"updateBookMetadata",arguments);
        var second = confirmations.issue(actor,4,2,"updateBookMetadata",arguments);
        assertThat(first.token()).isNotBlank().isNotEqualTo(second.token());
        confirmations.consume(actor,4,2,first.tool(),arguments,first.token());
        assertThatCode(() -> confirmations.consume(actor,4,2,second.tool(),arguments,second.token())).doesNotThrowAnyException();
    }

    private static void assertConflict(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }
    private static UserPrincipal actor(long user,long tenant) { return new UserPrincipal(user,tenant,21,31,1,1,1,"fixture"); }
    private static final class MutableClock extends Clock {
        private Instant time = Instant.parse("2026-11-28T00:00:00Z");
        void advanceSeconds(long seconds) { time = time.plusSeconds(seconds); }
        @Override public Instant instant() { return time; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(time,zone); }
    }
}
