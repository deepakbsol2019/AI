package com.book.retrieval;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.book.retrieval.BookRetrievalServiceImpl;
import com.book.download.pdf.TopicPdfSource;
import com.book.dto.BookSearchCriteria;
import com.book.dto.BookSearchResponse;
import com.book.entity.BookDetails;
import com.book.entity.TopicDetails;
import com.book.repository.BookDetailsRepository;
import com.book.repository.TopicDetailsRepository;
import com.book.search.service.SearchService;
import com.book.tools.ServiceToolAccess;
import com.book.user.security.TenantContext;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class BookRetrievalServiceTests {
    @TempDir Path directory;
    private final SearchService search = mock(SearchService.class);
    private final BookDetailsRepository books = mock(BookDetailsRepository.class);
    private final TopicDetailsRepository topics = mock(TopicDetailsRepository.class);
    private final ServiceToolAccess access = mock(ServiceToolAccess.class);
    private BookRetrievalServiceImpl service;
    private BookDetails book;
    private TenantContext.Scope scope;

    @BeforeEach void setUp() {
        scope = TenantContext.use(1, 11L, false);
        service = new BookRetrievalServiceImpl(search, books, topics, new TopicPdfSource(directory.toString()), access);
        book = new BookDetails(); book.setBookId(7L); book.setTenantId(1L); book.setBookName("Algorithms"); book.setTotalPages(100);
        when(books.findById(7L)).thenReturn(Optional.of(book));
    }
    @AfterEach void close() { scope.close(); }

    @Test void retrievesActualPdfEvidenceWithOriginalPhysicalPageAndSharedPermissionChecks() throws Exception {
        var topic = saved(71, 10, "An introduction to the library", "Binary search halves the sorted search space.");
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        var result = service.searchBookContext("How does binary search work?", 7L);
        assertThat(result.sources()).hasSize(1);
        assertThat(result.sources().getFirst().excerpt()).contains("Binary search halves");
        assertThat(result.sources().getFirst().bookId()).isEqualTo(7);
        assertThat(result.sources().getFirst().topicId()).isEqualTo(71);
        assertThat(result.sources().getFirst().page()).isEqualTo(11);
        assertThat(result.note()).contains("2 pages");
        verify(access).require("GET", "/api/search/books");
        verify(access).require("GET", "/api/read/topics");
        verifyNoInteractions(search);
    }

    @Test void discoversCandidatesThroughTheExistingCatalogSearch() throws Exception {
        var topic = saved(71, 1, "Binary search is logarithmic.");
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        var resultBook = new BookSearchResponse.BookResult(7L,"Algorithms","Reference","Author",null,1,null,null,null,null,0,List.of());
        when(search.searchBooks(any())).thenReturn(new BookSearchResponse(List.of(resultBook),0,3,1,1));
        var result = service.searchBookContext("binary search", null);
        assertThat(result.sources()).singleElement().satisfies(source -> assertThat(source.excerpt()).contains("logarithmic"));
        verify(search).searchBooks(new BookSearchCriteria(null,null,null,null,null,"binary search",0,3));
    }

    @Test void scansABoundedCatalogWindowWhenOnlyPdfTextContainsTheQuery() throws Exception {
        var topic = saved(71,1,"Binary search is logarithmic.");
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        var resultBook = new BookSearchResponse.BookResult(7L,"Algorithms","Reference","Author",null,1,null,null,null,null,0,List.of());
        when(search.searchBooks(any())).thenAnswer(invocation -> {
            BookSearchCriteria criteria = invocation.getArgument(0);
            return new BookSearchResponse(criteria.query() == null ? List.of(resultBook) : List.of(),0,3,criteria.query() == null ? 1 : 0,1);
        });
        assertThat(service.searchBookContext("binary search",null).sources()).singleElement()
                .satisfies(source -> assertThat(source.excerpt()).contains("logarithmic"));
        verify(search).searchBooks(new BookSearchCriteria(null,null,null,null,null,null,0,3));
    }

    @Test void missingOrInconsistentSavedPageBoundariesNeverInventACitationPage() throws Exception {
        var topic = saved(71,1,"Binary search is logarithmic.");
        topic.setStartPage(null);
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        assertThat(service.searchBookContext("binary",7L).sources()).singleElement()
                .satisfies(source -> assertThat(source.page()).isNull());
        topic.setStartPage(101); topic.setEndPage(101);
        assertThat(service.searchBookContext("binary",7L).sources()).singleElement()
                .satisfies(source -> assertThat(source.page()).isNull());
    }

    @Test void rejectsForeignBookAndTopicBeforeResolvingTheirFiles() throws Exception {
        book.setTenantId(2L);
        assertThatThrownBy(() -> service.searchBookContext("binary",7L)).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(topics);
        book.setTenantId(1L);
        var topic = saved(71,1,"Foreign secret content");
        var foreign = new BookDetails(); foreign.setBookId(7L); foreign.setTenantId(2L); topic.setBookDetails(foreign);
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        assertThatThrownBy(() -> service.searchBookContext("secret",7L)).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test void anOutsideTenantStoredPathCannotSupplyDocumentEvidence() throws Exception {
        var topic = saved(71,1,"TOP SECRET OUTSIDE TENANT");
        var outside = Files.createDirectories(directory.resolve("2")).resolve("outside.pdf");
        Files.move(Path.of(topic.getPdfPath()),outside); topic.setPdfPath(outside.toString());
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        var result = service.searchBookContext("secret",7L);
        assertThat(result.sources()).isEmpty();
        assertThat(result.note()).contains("unavailable", "No readable document evidence").doesNotContain("TOP SECRET");
    }

    @Test void authorizationFailureStopsBeforeAnyCatalogOrPdfAccess() {
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN,"Denied")).when(access).require("GET","/api/read/topics");
        assertThatThrownBy(() -> service.searchBookContext("binary",7L)).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(search,books,topics);
    }

    @Test void rejectsMissingInvalidOrUnboundedArguments() {
        for (String text : new String[]{null," ","q".repeat(501),"query\u0000"})
            assertThatThrownBy(() -> service.searchBookContext(text,7L)).isInstanceOfSatisfying(ResponseStatusException.class,
                    failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.searchBookContext("binary",0L)).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        verifyNoInteractions(search,books,topics);
    }

    @Test void boundsPageWorkExcerptSizeAndSourceCount() throws Exception {
        String[] pages = new String[40];
        java.util.Arrays.fill(pages,"binary " + "relevant ".repeat(400));
        pages[39] = "A secret on an uninspected page.";
        var topic = saved(71,1,pages);
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        var result = service.searchBookContext("binary",7L);
        assertThat(result.sources()).hasSize(6).allSatisfy(source -> {
            assertThat(source.excerpt().length()).isLessThanOrEqualTo(1800);
            assertThat(source.excerpt()).doesNotContain("uninspected");
            assertThat(source.page()).isLessThanOrEqualTo(32);
        });
        assertThat(result.note()).contains("32 pages", "limits were reached");
    }

    @Test void oversizedAndUnreadableSourcesProduceAnHonestEmptyResult() throws Exception {
        var topic = saved(71,1,"binary");
        try (var file = new RandomAccessFile(topic.getPdfPath(),"rw")) { file.setLength(21L * 1024 * 1024); }
        when(topics.findAllByBookDetailsBookIdOrderByTopicIdAsc(7L)).thenReturn(List.of(topic));
        var result = service.searchBookContext("binary",7L);
        assertThat(result.sources()).isEmpty();
        assertThat(result.note()).contains("over the size limit", "No readable document evidence");
        Files.writeString(Path.of(topic.getPdfPath()),"This is not a PDF.");
        assertThat(service.searchBookContext("binary",7L).sources()).isEmpty();
    }

    private TopicDetails saved(long id, int startPage, String... textPages) throws Exception {
        var target = Files.createDirectories(directory.resolve("1")).resolve(id + ".pdf");
        try (var document = new PDDocument()) {
            for (String text : textPages) {
                var page = new PDPage(); document.addPage(page);
                try (var content = new PDPageContentStream(document,page)) {
                    content.beginText(); content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),10);
                    content.newLineAtOffset(40,700); content.showText(text); content.endText();
                }
            }
            document.save(target.toFile());
        }
        var topic = new TopicDetails(); topic.setTopicId(id); topic.setBookDetails(book); topic.setTopicName("Search");
        topic.setStartPage(startPage); topic.setEndPage(startPage + textPages.length - 1); topic.setPdfPath(target.toString());
        return topic;
    }
}
