package com.book.spreadsheet.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.book.spreadsheet.persistence.SpreadsheetRepository;
import com.book.storage.*;
import com.book.user.AuthTestDatabase;
import com.book.user.config.*;
import com.book.user.dto.AuthenticatedIdentity;
import com.book.user.exception.UserExceptionHandler;
import com.book.user.provider.OidcIntegration;
import com.book.user.security.*;
import com.book.user.service.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.core.io.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** Real browser bearer/session/ACL filters and persisted sheet rows, with no service JWT shortcut. */
class SpreadsheetJsonHttpTests {
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    @EnableWebMvc @EnableTransactionManagement
    @Import({AuthSettings.class,UserSecurityConfiguration.class,AuthCookies.class,AuthRateLimiter.class,
            AccessTokenService.class,SessionService.class,SecurityAuditService.class,AuthorizationService.class,
            TenantProvisioningService.class,UserExceptionHandler.class,SpreadsheetController.class,
            SpreadsheetReadService.class,SpreadsheetRepository.class,DocumentFileStore.class})
    static class Config {
        @Bean JdbcTemplate jdbc(){return AuthTestDatabase.create();}
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc){return new DataSourceTransactionManager(jdbc.getDataSource());}
        @Bean @Primary Clock clock(){return Clock.systemUTC();}
        @Bean TenantStoragePaths storage(){return AuthTestDatabase.storage();}
        @Bean OidcIntegration oidc(){return mock(OidcIntegration.class);}
    }
    AnnotationConfigWebApplicationContext context;
    MockMvc mvc;JdbcTemplate jdbc;SpreadsheetRepository repository;SessionService sessions;
    TenantProvisioningService.ProvisionedAccount actor,foreign;
    long file,first,second;
    @BeforeEach void setup()throws Exception {
        context=new AnnotationConfigWebApplicationContext();context.setServletContext(new MockServletContext());
        context.setEnvironment(new MockEnvironment().withProperty("app.user.jwt.secret",Base64.getEncoder().encodeToString(new byte[32])));
        context.register(Config.class);context.refresh();
        jdbc=context.getBean(JdbcTemplate.class);repository=context.getBean(SpreadsheetRepository.class);sessions=context.getBean(SessionService.class);
        var provisioning=context.getBean(TenantProvisioningService.class);
        actor=provisioning.create("INDIVIDUAL",null,"json-view@example.com","JSON viewer",null,null,true);
        foreign=provisioning.create("INDIVIDUAL",null,"json-foreign@example.com","Foreign viewer",null,null,true);
        for(long user:List.of(actor.userId(),foreign.userId()))
            jdbc.update("INSERT INTO local_credentials(user_id,password_hash,password_changed_at,failed_attempts,created_at,updated_at) VALUES(?,'disposable-session-fixture',CURRENT_TIMESTAMP,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",user);
        jdbc.execute("CREATE TABLE pdf_file_details(book_id BIGINT AUTO_INCREMENT PRIMARY KEY,tenant_id BIGINT,book_name VARCHAR(255))");
        jdbc.execute("CREATE TABLE pdf_file_status(book_upload_id BIGINT AUTO_INCREMENT PRIMARY KEY,tenant_id BIGINT NOT NULL,uploader_user_id BIGINT NOT NULL,file_name VARCHAR(1024),book_name VARCHAR(255),created_at DATETIME(6),updated_at DATETIME(6),processing_state VARCHAR(16),status VARCHAR(16) NOT NULL,message LONGTEXT NOT NULL,UNIQUE(tenant_id,book_upload_id))");
        String ddl=new ClassPathResource("db/manual/20261126_spreadsheets.sql").getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("(?m)^SET time_zone[^;]*;","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci","");
        new ResourceDatabasePopulator(new ByteArrayResource(AuthTestDatabase.documentTableNames(ddl).getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
        file=repository.reserve(actor.tenantId(),actor.userId(),"Stored.xlsx","Stored","XLSX").file().fileId();
        repository.original(actor.tenantId(),actor.userId(),file,"unused-original",2);
        first=sheet("First",1,"001");second=sheet("Second",2,"002");
        repository.complete(actor.tenantId(),actor.userId(),file,Map.of(first,1L,second,1L));
        mvc=MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }
    @AfterEach void close(){if(context!=null)context.close();}

    @Test void browserBearerCanRetrieveWholeWorkbookOrExactlyOneSheetAsStoredJson()throws Exception {
        String bearer=token(actor);
        var all=mvc.perform(get(filePath()).header("Authorization",bearer)).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(all)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.sheets.length()").value(2)).andExpect(jsonPath("$.sheets[0].sheetId").value(first))
                .andExpect(jsonPath("$.sheets[1].rows[0].payload.column_1").value("002"));
        var single=mvc.perform(get(sheetPath(second)).header("Authorization",bearer)).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(single)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.sheetId").value(second)).andExpect(jsonPath("$.sheets").doesNotExist())
                .andExpect(jsonPath("$.rows[0].rowNumber").value(2)).andExpect(jsonPath("$.rows[0].payload.column_1").value("002"));
        assertThat(TenantContext.currentTenantId()).isNull();
    }
    @Test void missingAuthenticationAndMissingViewPermissionDenyBothBulkRoutes()throws Exception {
        mvc.perform(get(filePath())).andExpect(status().isUnauthorized());
        mvc.perform(get(sheetPath(first))).andExpect(status().isUnauthorized());
        jdbc.update("DELETE FROM role_permissions WHERE tenant_id=? AND permission_id IN(SELECT permission_id FROM permissions WHERE permission_code='BOOKS.VIEW')",actor.tenantId());
        String bearer=token(actor);
        mvc.perform(get(filePath()).header("Authorization",bearer)).andExpect(status().isForbidden());
        mvc.perform(get(sheetPath(first)).header("Authorization",bearer)).andExpect(status().isForbidden());
    }
    @Test void otherTenantsAndUnrelatedSheetsCannotBeExported()throws Exception {
        mvc.perform(get(filePath()).header("Authorization",token(foreign))).andExpect(status().isNotFound());
        mvc.perform(get(sheetPath(first)).header("Authorization",token(foreign))).andExpect(status().isNotFound());
        var other=repository.reserve(actor.tenantId(),actor.userId(),"Other.csv","Other","CSV").file().fileId();
        var unrelated=repository.createSheet(actor.tenantId(),actor.userId(),other,1,"Other",1,Map.of("column_1","Header"));
        mvc.perform(get(sheetPath(unrelated.sheetId())).header("Authorization",token(actor))).andExpect(status().isNotFound());
    }
    @Test void endpointMigrationIsIdempotentPrivateAndReusesOnlyTheExistingReadPermission()throws Exception {
        long grants=jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions",Long.class);
        String sql=new ClassPathResource("db/manual/20261129_spreadsheet_json_endpoints.sql").getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("(?m)^SET time_zone[^;]*;","").replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
        var migration=new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
        migration.execute(jdbc.getDataSource());migration.execute(jdbc.getDataSource());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM api_endpoints WHERE path_pattern IN('/api/spreadsheets/{fileId}/data','/api/spreadsheets/{fileId}/sheets/{sheetId}/data') AND is_public=FALSE AND is_active=TRUE",Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM endpoint_permissions ep JOIN api_endpoints e ON e.endpoint_id=ep.endpoint_id JOIN permissions p ON p.permission_id=ep.permission_id WHERE e.path_pattern IN('/api/spreadsheets/{fileId}/data','/api/spreadsheets/{fileId}/sheets/{sheetId}/data') AND p.permission_code='BOOKS.VIEW'",Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions",Long.class)).isEqualTo(grants);
        jdbc.update("UPDATE api_endpoints SET is_active=FALSE WHERE path_pattern='/api/spreadsheets/{fileId}/data'");
        mvc.perform(get(filePath()).header("Authorization",token(actor))).andExpect(status().isForbidden());
    }
    private long sheet(String name,int index,String value){
        var sheet=repository.createSheet(actor.tenantId(),actor.userId(),file,index,name,1,Map.of("column_1","ID"));
        repository.sheetArtifact(actor.tenantId(),actor.userId(),file,sheet.sheetId(),"unused-sheet");
        repository.insertRows(actor.tenantId(),actor.userId(),file,sheet.sheetId(),List.of(Map.of("column_1",value)),List.of(2L));return sheet.sheetId();
    }
    private String token(TenantProvisioningService.ProvisionedAccount account){
        return "Bearer "+sessions.issue(new AuthenticatedIdentity(account.userId(),account.tenantId(),account.membershipId(),"PASSWORD",null,null,1)).response().accessToken();
    }
    private String filePath(){return "/api/spreadsheets/"+file+"/data";}
    private String sheetPath(long sheet){return "/api/spreadsheets/"+file+"/sheets/"+sheet+"/data";}
}
