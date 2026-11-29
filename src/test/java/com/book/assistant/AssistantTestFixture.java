package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import com.book.dto.BookSearchResponse;
import com.book.search.service.SearchService;
import com.book.user.AuthTestDatabase;
import com.book.user.security.UserPrincipal;
import com.book.user.service.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Production migration/ACL/transactions with test-only provider and search adapters. */
final class AssistantTestFixture {
    final JdbcTemplate jdbc = AuthTestDatabase.create();
    final SessionService sessions = mock(SessionService.class);
    final SearchService search = mock(SearchService.class);
    final FixtureProvider provider = new FixtureProvider();
    final AssistantProviderRegistry providers = new AssistantProviderRegistry(List.of(provider));
    final AssistantAccess access;
    final AssistantHandlers handlers;
    final AssistantRepository repository;
    final AssistantService service;
    final UserPrincipal actor, foreign;
    final long role;
    AssistantTestFixture() {
        var provisioning = new TenantProvisioningService(jdbc, Clock.systemUTC(), AuthTestDatabase.storage());
        var one = provisioning.create("INDIVIDUAL", null, "assistant-one@example.com", "One", null, null, true);
        var two = provisioning.create("INDIVIDUAL", null, "assistant-two@example.com", "Two", null, null, true);
        actor = new UserPrincipal(one.userId(), one.tenantId(), one.membershipId(), 1, 1, 1, 1, "fixture");
        foreign = new UserPrincipal(two.userId(), two.tenantId(), two.membershipId(), 2, 1, 1, 1, "fixture");
        role = jdbc.queryForObject("SELECT role_id FROM user_roles WHERE tenant_id=? AND membership_id=?", Long.class, actor.tenantId(), actor.membershipId());
        jdbc.execute("CREATE TABLE pdf_file_author_details(aouthor_id BIGINT PRIMARY KEY,author_name VARCHAR(255),created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE pdf_file_details(book_id BIGINT PRIMARY KEY,tenant_id BIGINT,author_id BIGINT,book_name VARCHAR(255),book_type VARCHAR(120),book_details CLOB,total_pages INT,book_upload_id BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE pdf_file_topic_details(topic_id BIGINT PRIMARY KEY,book_id BIGINT,topic_name VARCHAR(255),details CLOB,start_page INT,end_page INT,printed_start_page INT,printed_end_page INT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.update("INSERT INTO pdf_file_author_details VALUES(1,'Synthetic author',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        book(7, actor.tenantId(), "XYZ"); book(8, actor.tenantId(), "XYZ alternate"); book(99, foreign.tenantId(), "Foreign book");
        when(sessions.validate(any())).thenAnswer(call -> call.getArgument(0));
        access = new AssistantAccess(sessions, new AuthorizationService(jdbc), jdbc);
        handlers = new AssistantHandlers(search, jdbc, access, new AssistantSchema());
        repository = new AssistantRepository(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()));
        service = new AssistantService(repository, access, handlers, providers, new AssistantInputPolicy("malware,phishing"));
        jdbc.update("INSERT INTO role_permissions(tenant_id,role_id,permission_id,is_explicit,created_at,updated_at) SELECT ?,?,permission_id,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM permissions WHERE permission_code LIKE 'ASSISTANT.%' AND permission_code<>'ASSISTANT.MANAGE'", actor.tenantId(), role);
        ModelConfig model = repository.saveModel("default", new ModelInput("fixture", "fixture", "fixture-model", "http://127.0.0.1:11434", null, "STRUCTURED_JSON", Map.of(), false), false, Map.of());
        repository.verified(model, Map.of("verified", true, "settingsFingerprint", AssistantProviderRegistry.fingerprint(model)), true);
    }
    private void book(long id, long tenant, String name) { jdbc.update("INSERT INTO pdf_file_details VALUES(?,?,1,?,'Test','Book details',12,NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", id, tenant, name); }
    void revoke(String code) { jdbc.update("DELETE FROM role_permissions WHERE tenant_id=? AND role_id=? AND permission_id IN (SELECT permission_id FROM permissions WHERE permission_code=?)", actor.tenantId(), role, code); }
    void superUser() { jdbc.update("UPDATE roles SET role_code='SUPER_USER',is_system=TRUE WHERE role_id=?", role); }
    RunView create(String message) { return service.create(actor, new CreateRun(UUID.randomUUID().toString(), message, Map.of("page", "/"))); }
    static Decision call(String key, Map<String,Object> arguments) { return new Decision(new Call(key, 1, arguments, null), null, false); }
    void results(long... ids) {
        var books = new ArrayList<BookSearchResponse.BookResult>();
        for (long id : ids) books.add(new BookSearchResponse.BookResult(id, "RESULT_ONLY_" + id, "Test", "Author", "Never retained", 12, null, null, null, null, 0, List.of()));
        when(search.searchBooks(any())).thenReturn(new BookSearchResponse(books, 0, 20, books.size(), books.isEmpty() ? 0 : 1));
    }
    Step dispatch(RunView run) { return run.steps().stream().filter(step -> step.status().equals("DISPATCHED")).findFirst().orElseThrow(); }
    RunView claim(RunView run, Step step) { return service.claim(actor, run.id(), step.id(), new StepIdentity(step.actionKey(), step.actionVersion())); }
    RunView ack(RunView run, Step step) { return service.acknowledge(actor, run.id(), step.id(), new Acknowledgment(step.actionKey(), step.actionVersion(), "SUCCEEDED")); }
    long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }
    static void await(CountDownLatch latch) { try { if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture timed out"); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); } }
    static final class FixtureProvider implements AssistantProviderAdapter {
        final Queue<Decision> decisions = new ConcurrentLinkedQueue<>();
        final AtomicInteger calls = new AtomicInteger(), verifications = new AtomicInteger();
        volatile Supplier<Decision> handler;
        public String key() { return "fixture"; }
        public void validate(ModelConfig model) { if (!"fixture".equals(model.provider())) throw new IllegalArgumentException("Wrong fixture provider"); }
        public Decision next(ModelConfig model, List<Action> actions, String request, Map<String,Object> context, List<Map<String,Object>> observations) { calls.incrementAndGet(); if (handler != null) return handler.get(); Decision next = decisions.poll(); return next == null ? new Decision(null, null, true) : next; }
        public Map<String,Object> verify(ModelConfig model) { verifications.incrementAndGet(); return Map.of("verified", true, "settingsFingerprint", AssistantProviderRegistry.fingerprint(model)); }
    }
}
