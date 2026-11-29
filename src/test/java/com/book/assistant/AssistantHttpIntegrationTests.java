package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.book.dto.BookSearchResponse;
import com.book.search.service.SearchService;
import com.book.storage.TenantStoragePaths;
import com.book.user.AuthTestDatabase;
import com.book.user.config.*;
import com.book.user.controller.AuthController;
import com.book.user.dto.AuthenticatedIdentity;
import com.book.user.exception.UserExceptionHandler;
import com.book.user.provider.*;
import com.book.user.repository.AccountRepository;
import com.book.user.security.*;
import com.book.user.service.*;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Actual controller/filter/session/ACL/CSRF/schema; only outbound provider/search/mail are fixtures. */
class AssistantHttpIntegrationTests {
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    @EnableWebMvc @EnableTransactionManagement
    @Import({AuthSettings.class,UserSecurityConfiguration.class,CredentialDeliveryConfiguration.class,
            AuthCookies.class,AuthRateLimiter.class,AccessTokenService.class,SessionService.class,
            SecurityAuditService.class,AuthorizationService.class,TenantProvisioningService.class,
            PasswordService.class,MfaService.class,AccountRepository.class,AuthController.class,
            UserExceptionHandler.class,TrustedOidcProviders.class,OidcIdentityService.class,OidcIntegration.class,
            AssistantController.class,AssistantService.class,AssistantRepository.class,AssistantAccess.class,
            AssistantHandlers.class,AssistantSchema.class,AssistantProviderRegistry.class,AssistantInputPolicy.class})
    static class Config {
        @Bean JdbcTemplate jdbc() { return AuthTestDatabase.create(); }
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); }
        @Bean @org.springframework.context.annotation.Primary Clock clock() { return Clock.systemUTC(); }
        @Bean TenantStoragePaths storage() { return AuthTestDatabase.storage(); }
        @Bean CredentialMailService mail() { return mock(CredentialMailService.class); }
        @Bean SearchService search() { return mock(SearchService.class); }
        @Bean HttpProvider provider() { return new HttpProvider(); }
    }
    static class HttpProvider implements AssistantProviderAdapter {
        final Queue<Decision> decisions=new ConcurrentLinkedQueue<>();
        final AtomicInteger calls=new AtomicInteger(),verifications=new AtomicInteger();
        public String key() { return "http-fixture"; }
        public void validate(ModelConfig model) { if (!"http-fixture".equals(model.provider()))throw new IllegalArgumentException("Unexpected fixture provider."); }
        public Decision next(ModelConfig model,List<Action> actions,String request,Map<String,Object> context,List<Map<String,Object>> observations) {
            calls.incrementAndGet();Decision decision=decisions.poll();return decision==null?new Decision(null,null,true):decision;
        }
        public Map<String,Object> verify(ModelConfig model) { verifications.incrementAndGet();return Map.of("verified",true,"settingsFingerprint",AssistantProviderRegistry.fingerprint(model)); }
    }
    AnnotationConfigWebApplicationContext context;
    JdbcTemplate jdbc;MockMvc mvc;SessionService sessions;SearchService search;HttpProvider provider;
    TenantProvisioningService.ProvisionedAccount actor,foreign;
    AuthenticatedIdentity sameTenant;
    Cookie csrfCookie;String csrf;
    final JsonMapper json=JsonMapper.builder().build();

    @BeforeEach void setup() throws Exception {
        context=new AnnotationConfigWebApplicationContext();context.setServletContext(new MockServletContext());
        context.setEnvironment(new MockEnvironment().withProperty("app.user.jwt.secret",Base64.getEncoder().encodeToString(new byte[32])));
        context.register(Config.class);context.refresh();jdbc=context.getBean(JdbcTemplate.class);sessions=context.getBean(SessionService.class);
        search=context.getBean(SearchService.class);provider=context.getBean(HttpProvider.class);
        var tenants=context.getBean(TenantProvisioningService.class);
        actor=tenants.create("ORGANIZATION","PASSWORD","assistant-http@example.com","HTTP user","assistant-http","Assistant HTTP",true);
        foreign=tenants.create("ORGANIZATION","PASSWORD","assistant-foreign@example.com","Foreign user","assistant-foreign","Foreign HTTP",true);
        sameTenant=member();
        for(long user:List.of(actor.userId(),foreign.userId(),sameTenant.userId()))
            jdbc.update("INSERT INTO local_credentials(user_id,password_hash,password_changed_at,failed_attempts,created_at,updated_at) VALUES(?,'disposable-session-fixture',CURRENT_TIMESTAMP,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",user);
        jdbc.execute("CREATE TABLE pdf_file_author_details(aouthor_id BIGINT PRIMARY KEY,author_name VARCHAR(255),created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE pdf_file_details(book_id BIGINT PRIMARY KEY,tenant_id BIGINT,author_id BIGINT,book_name VARCHAR(255),book_type VARCHAR(120),book_details CLOB,total_pages INT,book_upload_id BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE pdf_file_topic_details(topic_id BIGINT PRIMARY KEY,book_id BIGINT,topic_name VARCHAR(255),details CLOB,start_page INT,end_page INT,printed_start_page INT,printed_end_page INT,created_at TIMESTAMP,updated_at TIMESTAMP)");
        jdbc.update("INSERT INTO pdf_file_author_details VALUES(1,'Synthetic author',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        book(7,actor.tenantId(),"XYZ");book(8,actor.tenantId(),"XYZ second edition");book(99,foreign.tenantId(),"Foreign title");
        jdbc.update("INSERT INTO pdf_file_topic_details VALUES(1,7,'First topic','Topic content',1,3,1,3,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        var repository=context.getBean(AssistantRepository.class);
        var configured=repository.saveModel("default",new ModelInput("http-fixture","http-fixture","fixture-model","http://127.0.0.1:11434",null,"STRUCTURED_JSON",Map.of(),false),false,Map.of());
        repository.verified(configured,Map.of("verified",true,"settingsFingerprint",AssistantProviderRegistry.fingerprint(configured)),true);
        mvc=MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        var initial=mvc.perform(get("/api/user/auth/csrf")).andExpect(status().isOk()).andReturn();
        csrfCookie=initial.getResponse().getCookie("XSRF-TOKEN");csrf=body(initial).path("token").asText();
    }
    @AfterEach void close() { if(context!=null)context.close(); }

    @Test void unauthenticatedAndNoUseRequestsAreRejectedBeforeProviderOrRunCreation() throws Exception {
        String request=request("Open Home",Map.of());String bearer=token(actor);
        mvc.perform(post("/api/assistant/runs").contentType("application/json").content(request)).andExpect(status().isUnauthorized());
        mvc.perform(mutation(post("/api/assistant/runs"),request).header("Authorization",bearer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/assistant/capabilities").header("Authorization",bearer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/assistant/books/7").param("runId","1").param("stepId","1").header("Authorization",bearer)).andExpect(status().isForbidden());
        assertThat(provider.calls.get()).isZero();assertThat(count("assistant_run")).isZero();verifyNoInteractions(search);
    }

    @Test void csrfRevokedTokensAndDisabledEndpointPolicyStopTheRealController() throws Exception {
        grant("ASSISTANT.USE","ASSISTANT.OPEN_HOME");var session=issue(actor);String bearer=bearer(session);
        mvc.perform(post("/api/assistant/runs").header("Authorization",bearer).contentType("application/json").content(request("Open Home",Map.of()))).andExpect(status().isForbidden());
        jdbc.update("UPDATE api_endpoints SET is_active=FALSE WHERE path_pattern='/api/assistant/runs' AND http_method='POST'");
        mvc.perform(mutation(post("/api/assistant/runs"),request("Open Home",Map.of())).header("Authorization",bearer)).andExpect(status().isForbidden());
        jdbc.update("UPDATE api_endpoints SET is_active=TRUE WHERE path_pattern='/api/assistant/runs' AND http_method='POST'");
        sessions.logout(session.refreshToken());
        mvc.perform(mutation(post("/api/assistant/runs"),request("Open Home",Map.of())).header("Authorization",bearer)).andExpect(status().isUnauthorized());
        assertThat(provider.calls.get()).isZero();assertThat(count("assistant_run")).isZero();verifyNoInteractions(search);
    }

    @Test void hiddenActionIdsAndResourcePermissionBypassesCannotDispatchOrWriteSuccess() throws Exception {
        grant("ASSISTANT.USE","ASSISTANT.SEARCH_BOOKS");provider.decisions.add(call("VIEW_PDF",Map.of("bookId",7)));
        mvc.perform(mutation(post("/api/assistant/runs"),request("VIEW_PDF this PDF",Map.of("selectedBookId",7))).header("Authorization",token(actor))).andExpect(status().isForbidden());
        assertThat(count("assistant_step")).isZero();assertThat(count("assistant_history")).isZero();verifyNoInteractions(search);
        revoke("BOOKS.VIEW");int before=provider.calls.get();
        mvc.perform(mutation(post("/api/assistant/runs"),request("Find XYZ",Map.of())).header("Authorization",token(actor))).andExpect(status().isForbidden());
        assertThat(provider.calls.get()).isEqualTo(before);assertThat(count("assistant_history")).isZero();verifyNoInteractions(search);
    }

    @Test void xyzPdfUsesActualRecordsAndRequiresBoundClaimBeforeLookupAndIdempotentAck() throws Exception {
        grantAllActions();results(7);provider.decisions.add(call("SEARCH_BOOKS",Map.of("query","XYZ")));provider.decisions.add(call("VIEW_PDF",Map.of("bookId",7)));
        String bearer=token(actor);String original=request("Show the XYZ PDF",Map.of());
        var created=mvc.perform(mutation(post("/api/assistant/runs"),original).header("Authorization",bearer)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andReturn();
        JsonNode run=body(created);long id=run.path("id").asLong(),step=run.path("steps").get(1).path("id").asLong();
        assertThat(run.path("status").asText()).isEqualTo("RUNNING");assertThat(run.path("steps").size()).isEqualTo(2);assertThat(run.path("history").size()).isEqualTo(1);
        var duplicate=mvc.perform(mutation(post("/api/assistant/runs"),original).header("Authorization",bearer)).andExpect(status().isOk()).andReturn();
        assertThat(body(duplicate).path("id").asLong()).isEqualTo(id);assertThat(provider.calls.get()).isEqualTo(2);
        lookup(bearer,7,id,step).andExpect(status().isConflict());
        mvc.perform(mutation(post(ackPath(id,step)),ack("VIEW_PDF","SUCCEEDED")).header("Authorization",bearer)).andExpect(status().isConflict());
        mvc.perform(mutation(post(claimPath(id,step)),identity("SHOW_TOPICS")).header("Authorization",bearer)).andExpect(status().isConflict());
        mvc.perform(mutation(post(claimPath(id,step)),identity("VIEW_PDF")).header("Authorization",bearer)).andExpect(status().isOk());
        mvc.perform(mutation(post(claimPath(id,step)),identity("VIEW_PDF")).header("Authorization",bearer)).andExpect(status().isConflict());
        lookup(bearer,8,id,step).andExpect(status().isConflict());lookup(bearer,99,id,step).andExpect(status().isConflict());
        lookup(bearer,7,id,step).andExpect(status().isOk()).andExpect(jsonPath("$.bookId").value(7)).andExpect(jsonPath("$.bookName").value("XYZ"));
        var completed=mvc.perform(mutation(post(ackPath(id,step)),ack("VIEW_PDF","SUCCEEDED")).header("Authorization",bearer)).andExpect(status().isOk()).andReturn();
        assertThat(body(completed).path("status").asText()).isEqualTo("SUCCEEDED");assertThat(body(completed).path("history").size()).isEqualTo(2);
        mvc.perform(mutation(post(ackPath(id,step)),ack("VIEW_PDF","SUCCEEDED")).header("Authorization",bearer)).andExpect(status().isOk()).andExpect(jsonPath("$.history.length()").value(2));
        assertThat(provider.calls.get()).isEqualTo(2);assertThat(count("assistant_history")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT CAST(arguments AS VARCHAR) AS input_snapshot FROM assistant_step").toString()).doesNotContain("SEARCH_RESULT_ONLY","RESULT_BODY_ONLY");
        assertThat(jdbc.queryForList("SELECT CAST(action_input AS VARCHAR) AS input_snapshot FROM assistant_history").toString()).doesNotContain("SEARCH_RESULT_ONLY","RESULT_BODY_ONLY");
    }

    @Test void sameTenantOtherUserAndForeignSuperUserCannotReadOrAcknowledgeAnOwnedRun() throws Exception {
        grantAllActions();provider.decisions.add(call("OPEN_HOME",Map.of()));String bearer=token(actor);
        JsonNode run=create(bearer,"Open Home",Map.of());long id=run.path("id").asLong(),step=run.path("steps").get(0).path("id").asLong();
        jdbc.update("UPDATE roles SET role_code='SUPER_USER',is_system=TRUE WHERE tenant_id=?",foreign.tenantId());
        for(String foreignBearer:List.of("Bearer "+sessions.issue(sameTenant).response().accessToken(),token(foreign))) {
            mvc.perform(get("/api/assistant/runs/"+id).header("Authorization",foreignBearer)).andExpect(status().isNotFound());
            mvc.perform(mutation(post(claimPath(id,step)),identity("OPEN_HOME")).header("Authorization",foreignBearer)).andExpect(status().isNotFound());
            mvc.perform(mutation(post(ackPath(id,step)),ack("OPEN_HOME","SUCCEEDED")).header("Authorization",foreignBearer)).andExpect(status().isNotFound());
            mvc.perform(mutation(post("/api/assistant/runs/"+id+"/continue"),"{\"message\":\"continue\"}").header("Authorization",foreignBearer)).andExpect(status().isNotFound());
            mvc.perform(mutation(post("/api/assistant/runs/"+id+"/cancel"),"{}").header("Authorization",foreignBearer)).andExpect(status().isNotFound());
            lookup(foreignBearer,7,id,step).andExpect(status().isNotFound());
        }
        assertThat(count("assistant_history")).isZero();assertThat(provider.calls.get()).isEqualTo(1);
        mvc.perform(get("/api/assistant/runs/"+id).header("Authorization",bearer)).andExpect(status().isOk()).andExpect(jsonPath("$.steps[0].status").value("DISPATCHED"));
    }

    @Test void revokedActionRejectsFreshSessionBookLookupAndCompletionAfterAClaim() throws Exception {
        grantAllActions();provider.decisions.add(call("VIEW_PDF",Map.of("bookId",7)));String bearer=token(actor);
        JsonNode run=create(bearer,"Show this PDF",Map.of("selectedBookId",7));long id=run.path("id").asLong(),step=run.path("steps").get(0).path("id").asLong();
        mvc.perform(mutation(post(claimPath(id,step)),identity("VIEW_PDF")).header("Authorization",bearer)).andExpect(status().isOk());
        revoke("ASSISTANT.VIEW_PDF");
        lookup(bearer,7,id,step).andExpect(status().isUnauthorized());String fresh=token(actor);
        lookup(fresh,7,id,step).andExpect(status().isForbidden());
        mvc.perform(mutation(post(ackPath(id,step)),ack("VIEW_PDF","SUCCEEDED")).header("Authorization",fresh)).andExpect(status().isForbidden());
        assertThat(count("assistant_history")).isZero();assertThat(provider.calls.get()).isEqualTo(1);
    }

    @Test void ordinaryAssignedManagePermissionStillCannotConfigureWhileRealSuperUserCanVerify() throws Exception {
        grantAllActions();grant("ASSISTANT.MANAGE");String bearer=token(actor);
        mvc.perform(get("/api/assistant/admin/models").header("Authorization",bearer)).andExpect(status().isForbidden());
        mvc.perform(mutation(post("/api/assistant/admin/models/default/verify"),"{\"enable\":true}").header("Authorization",bearer)).andExpect(status().isForbidden());
        mvc.perform(mutation(put("/api/assistant/admin/models/default"),"{}").header("Authorization",bearer)).andExpect(status().isForbidden());
        assertThat(provider.verifications.get()).isZero();
        jdbc.update("UPDATE roles SET role_code='SUPER_USER',is_system=TRUE WHERE tenant_id=?",foreign.tenantId());String superBearer=token(foreign);
        mvc.perform(get("/api/assistant/admin/models").header("Authorization",superBearer)).andExpect(status().isOk());
        mvc.perform(mutation(post("/api/assistant/admin/models/default/verify"),"{\"enable\":true}").header("Authorization",superBearer)).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        assertThat(provider.verifications.get()).isEqualTo(1);
    }

    @Test void ambiguousTargetsWaitForARealChoiceAndNeverAcceptAForeignBook() throws Exception {
        grantAllActions();results(7,8);provider.decisions.add(call("SEARCH_BOOKS",Map.of("query","XYZ")));
        String bearer=token(actor);JsonNode run=create(bearer,"Show the XYZ PDF",Map.of());long id=run.path("id").asLong();
        assertThat(run.path("status").asText()).isEqualTo("WAITING_USER");assertThat(run.path("choices").size()).isEqualTo(2);
        mvc.perform(mutation(post("/api/assistant/runs/"+id+"/continue"),"{\"bookId\":99}").header("Authorization",bearer)).andExpect(status().isNotFound());
        provider.decisions.add(call("VIEW_PDF",Map.of("bookId",8)));
        mvc.perform(mutation(post("/api/assistant/runs/"+id+"/continue"),"{\"bookId\":8}").header("Authorization",bearer)).andExpect(status().isOk()).andExpect(jsonPath("$.steps[1].arguments.bookId").value(8));
        assertThat(count("assistant_history")).isEqualTo(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"ASSISTANT.SEARCH_BOOKS","BOOKS.VIEW"})
    void cachedSearchResultsAreNotReturnedAfterPermissionRevocationAndReauthentication(String permission) throws Exception {
        grantAllActions();results(7);provider.decisions.add(call("SEARCH_BOOKS",Map.of("query","XYZ")));
        String bearer=token(actor);JsonNode run=create(bearer,"Find XYZ",Map.of());long id=run.path("id").asLong();
        assertThat(run.path("results").size()).isEqualTo(1);revoke(permission);
        mvc.perform(get("/api/assistant/runs/"+id).header("Authorization",bearer)).andExpect(status().isUnauthorized());
        var response=mvc.perform(get("/api/assistant/runs/"+id).header("Authorization",token(actor))).andReturn();
        assertThat(response.getResponse().getStatus()).isIn(200,403);
        if(response.getResponse().getStatus()==200) {
            JsonNode visible=body(response);assertThat(visible.path("results").size()).isZero();assertThat(visible.path("choices").size()).isZero();
            assertThat(visible.path("history").size()).isEqualTo(1);
        }
        assertThat(response.getResponse().getContentAsString()).doesNotContain("SEARCH_RESULT_ONLY");
    }

    private AuthenticatedIdentity member() {
        jdbc.update("INSERT INTO users(display_name,primary_email,email_verified_at,status,security_version,created_at,updated_at) VALUES('Other member','assistant-member@example.com',CURRENT_TIMESTAMP,'ACTIVE',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        long user=jdbc.queryForObject("SELECT user_id FROM users WHERE primary_email='assistant-member@example.com'",Long.class);
        jdbc.update("INSERT INTO tenant_memberships(tenant_id,user_id,status,authz_version,joined_at,created_at,updated_at) VALUES(?,?,'ACTIVE',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",actor.tenantId(),user);
        long membership=jdbc.queryForObject("SELECT membership_id FROM tenant_memberships WHERE user_id=?",Long.class,user);
        jdbc.update("INSERT INTO user_roles(tenant_id,membership_id,role_id,granted_by_membership_id,granted_at) SELECT ?,?,role_id,NULL,CURRENT_TIMESTAMP FROM roles WHERE tenant_id=?",actor.tenantId(),membership,actor.tenantId());
        return new AuthenticatedIdentity(user,actor.tenantId(),membership,"PASSWORD",null,null,1);
    }
    private void grantAllActions() { grant("ASSISTANT.USE","ASSISTANT.OPEN_HOME","ASSISTANT.SEARCH_BOOKS","ASSISTANT.OPEN_BOOK","ASSISTANT.VIEW_PDF","ASSISTANT.SHOW_TOPICS"); }
    private void grant(String... codes) {
        long role=jdbc.queryForObject("SELECT role_id FROM roles WHERE tenant_id=?",Long.class,actor.tenantId());
        for(String code:codes)jdbc.update("INSERT INTO role_permissions(tenant_id,role_id,permission_id,is_explicit,created_at,updated_at) SELECT ?,?,permission_id,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM permissions p WHERE permission_code=? AND NOT EXISTS(SELECT 1 FROM role_permissions rp WHERE rp.role_id=? AND rp.permission_id=p.permission_id)",actor.tenantId(),role,code,role);
    }
    private void revoke(String code) { jdbc.update("DELETE FROM role_permissions WHERE tenant_id=? AND permission_id IN(SELECT permission_id FROM permissions WHERE permission_code=?)",actor.tenantId(),code); }
    private SessionService.IssuedSession issue(TenantProvisioningService.ProvisionedAccount account) { return sessions.issue(new AuthenticatedIdentity(account.userId(),account.tenantId(),account.membershipId(),"PASSWORD",null,null,1)); }
    private String token(TenantProvisioningService.ProvisionedAccount account) { return bearer(issue(account)); }
    private String bearer(SessionService.IssuedSession session) { return "Bearer "+session.response().accessToken(); }
    private String request(String message,Map<String,Object> uiContext) { return json.writeValueAsString(new CreateRun(UUID.randomUUID().toString(),message,uiContext)); }
    private String identity(String action) { return json.writeValueAsString(new StepIdentity(action,1)); }
    private String ack(String action,String state) { return json.writeValueAsString(new Acknowledgment(action,1,state)); }
    private String claimPath(long run,long step) { return "/api/assistant/runs/"+run+"/steps/"+step+"/claim"; }
    private String ackPath(long run,long step) { return "/api/assistant/runs/"+run+"/steps/"+step+"/ack"; }
    private MockHttpServletRequestBuilder mutation(MockHttpServletRequestBuilder request,String content) { return request.cookie(csrfCookie).header("X-XSRF-TOKEN",csrf).contentType("application/json").content(content); }
    private JsonNode body(MvcResult response) throws Exception { return json.readTree(response.getResponse().getContentAsString()); }
    private JsonNode create(String bearer,String message,Map<String,Object> input) throws Exception { return body(mvc.perform(mutation(post("/api/assistant/runs"),request(message,input)).header("Authorization",bearer)).andExpect(status().isOk()).andReturn()); }
    private ResultActions lookup(String bearer,long book,long run,long step) throws Exception { return mvc.perform(get("/api/assistant/books/"+book).param("runId",Long.toString(run)).param("stepId",Long.toString(step)).header("Authorization",bearer)); }
    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class); }
    private void book(long id,long tenant,String name) { jdbc.update("INSERT INTO pdf_file_details VALUES(?,?,1,?,'Test','Book details',12,NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",id,tenant,name); }
    private Decision call(String action,Map<String,Object> arguments) { return new Decision(new Call(action,1,arguments,null),null,false); }
    private void results(long... ids) {
        var books=new ArrayList<BookSearchResponse.BookResult>();
        for(long id:ids)books.add(new BookSearchResponse.BookResult(id,"SEARCH_RESULT_ONLY_"+id,"Test","Author","RESULT_BODY_ONLY",12,null,null,null,null,0,List.of()));
        when(search.searchBooks(any())).thenReturn(new BookSearchResponse(books,0,20,books.size(),books.isEmpty()?0:1));
    }
}
