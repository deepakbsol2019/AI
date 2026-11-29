package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import com.book.dto.BookSearchCriteria;
import com.book.dto.BookSearchResponse;
import com.book.search.service.SearchService;
import com.book.user.security.UserPrincipal;
import com.book.user.util.AuthRows;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Exact action/version/executor/handler bindings. Metadata cannot select code or SQL. */
@Component
public class AssistantHandlers {
    private final SearchService search;
    private final JdbcTemplate jdbc;
    private final AssistantAccess access;
    private final AssistantSchema schemas;
    private record Binding(String executor, String handler, Map<String,Object> schema, String label) { }
    private static final Map<String,Object> HOME = Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
    private static final Map<String,Object> QUERY = Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string", "minLength", 1, "maxLength", 500)), "required", List.of("query"), "additionalProperties", false);
    private static final Map<String,Object> BOOK = Map.of("type", "object", "properties", Map.of("bookId", Map.of("type", "integer", "minimum", 1)), "required", List.of("bookId"), "additionalProperties", false);
    private static final Map<String,Binding> BINDINGS = Map.of(
            "OPEN_HOME", new Binding("FRONTEND", "frontend.home", HOME, "Home opened"),
            "SEARCH_BOOKS", new Binding("BACKEND", "backend.searchBooks", QUERY, "Book search completed"),
            "OPEN_BOOK", new Binding("FRONTEND", "frontend.openBook", BOOK, "Book opened"),
            "VIEW_PDF", new Binding("FRONTEND", "frontend.viewPdf", BOOK, "PDF viewer opened"),
            "SHOW_TOPICS", new Binding("FRONTEND", "frontend.showTopics", BOOK, "Topics opened"));
    public AssistantHandlers(SearchService search, JdbcTemplate jdbc, AssistantAccess access, AssistantSchema schemas) { this.search = search; this.jdbc = jdbc; this.access = access; this.schemas = schemas; }
    public void definition(Action action) {
        var binding = BINDINGS.get(action.actionKey());
        if (binding == null || action.version() != 1 || !binding.executor().equals(action.executor()) || !binding.handler().equals(action.handlerKey())
                || !("ASSISTANT." + action.actionKey()).equals(action.permissionKey()) || !canonical(binding.schema()).equals(canonical(action.inputSchema())))
            throw AssistantSchema.invalid("This action version does not match a registered executable handler contract.");
        schemas.definition(action.inputSchema());
    }
    private Object canonical(Object value) {
        if (value instanceof Map<?,?> map) {
            var normalized = new TreeMap<String,Object>();
            map.forEach((key, item) -> { if (!Set.of("$schema", "title", "description").contains(key.toString()) && !("required".equals(key) && item instanceof List<?> items && items.isEmpty())) normalized.put(key.toString(), canonical(item)); });
            return normalized;
        }
        if (value instanceof List<?> values) return values.stream().map(this::canonical).toList();
        if (value instanceof Number number) return new java.math.BigDecimal(number.toString()).stripTrailingZeros();
        return value;
    }
    public void validate(UserPrincipal actor, Action action, Map<String,Object> arguments) {
        definition(action); if (!action.enabled()) throw AssistantRepository.conflict("The requested action is disabled.");
        schemas.validate(action.inputSchema(), arguments); access.action(actor, action);
        if (arguments.get("bookId") instanceof Number number) {
            long id;
            try { id = new java.math.BigDecimal(number.toString()).longValueExact(); } catch (ArithmeticException invalid) { throw AssistantSchema.invalid("The book ID is outside the supported range."); }
            access.resource(actor, id);
        }
        if (arguments.get("query") instanceof String query && query.isBlank()) throw AssistantSchema.invalid("Enter a nonblank book search query.");
    }
    public List<BookChoice> search(UserPrincipal actor, Action action, Map<String,Object> arguments) {
        validate(actor, action, arguments);
        if (!"SEARCH_BOOKS".equals(action.actionKey()) || !"BACKEND".equals(action.executor())) throw AssistantSchema.invalid("No backend handler is registered for this action.");
        String query = arguments.get("query").toString();
        BookSearchResponse response = search.searchBooks(new BookSearchCriteria(null, null, null, null, null, query, 0, 20));
        return response.books().stream().map(book -> { access.resource(actor, book.bookId()); return new BookChoice(book.bookId(), book.bookName()); }).toList();
    }
    public String label(Action action) { definition(action); return BINDINGS.get(action.actionKey()).label(); }
    public BookSearchResponse.BookResult book(UserPrincipal actor, long bookId) {
        access.resource(actor, bookId);
        var rows = jdbc.queryForList("SELECT b.*,a.author_name,a.created_at AS author_created_at,a.updated_at AS author_updated_at FROM pdf_file_details b LEFT JOIN pdf_file_author_details a ON a.aouthor_id=b.author_id WHERE b.book_id=? AND b.tenant_id=?", bookId, actor.tenantId());
        if (rows.size() != 1) throw AssistantRepository.missing();
        var row = rows.getFirst();
        List<BookSearchResponse.TopicResult> topics = jdbc.queryForList("SELECT t.* FROM pdf_file_topic_details t JOIN pdf_file_details b ON b.book_id=t.book_id WHERE b.book_id=? AND b.tenant_id=? ORDER BY t.topic_id", bookId, actor.tenantId()).stream()
                .map(topic -> new BookSearchResponse.TopicResult(AuthRows.number(topic,"topic_id"), Objects.toString(topic.get("topic_name"), ""), Objects.toString(topic.get("details"), null), integer(topic,"start_page"), integer(topic,"end_page"), integer(topic,"printed_start_page"), integer(topic,"printed_end_page"), AuthRows.instant(topic,"created_at"), AuthRows.instant(topic,"updated_at"))).toList();
        var authorId = AuthRows.nullableNumber(row,"author_id");
        var author = authorId == null ? null : new BookSearchResponse.AuthorResult(authorId, Objects.toString(row.get("author_name"), ""), AuthRows.instant(row,"author_created_at"), AuthRows.instant(row,"author_updated_at"));
        return new BookSearchResponse.BookResult(bookId, Objects.toString(row.get("book_name"), ""), Objects.toString(row.get("book_type"), "Unknown"), Objects.toString(row.get("author_name"), null), Objects.toString(row.get("book_details"), null), integer(row,"total_pages") == null ? 0 : integer(row,"total_pages"), AuthRows.nullableNumber(row,"book_upload_id"), AuthRows.instant(row,"created_at"), AuthRows.instant(row,"updated_at"), author, topics.size(), topics);
    }
    private static Integer integer(Map<String,Object> row, String name) { return row.get(name) instanceof Number number ? number.intValue() : null; }
}
