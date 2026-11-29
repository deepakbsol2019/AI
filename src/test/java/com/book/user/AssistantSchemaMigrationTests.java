package com.book.user;

import static org.assertj.core.api.Assertions.*;

import com.book.user.service.TenantProvisioningService;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/** H2 proves relational constraints; production MySQL smoke separately exercises trigger behavior. */
class AssistantSchemaMigrationTests {
    @Test void cleanAssistantInstallHasAllFiveInputOnlyTablesAndRepeatableSeeds() {
        var jdbc=AuthTestDatabase.createLegacy();
        for(String table:List.of("ai_support_turns","ai_chat_messages","ai_chat_preferences","ai_chat_pages"))jdbc.execute("DROP TABLE "+table);
        AssistantMigrationTestSupport.applyCurrent(jdbc);AssistantMigrationTestSupport.applyCurrent(jdbc);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='public'",Long.class)).isEqualTo(24);
        assertThat(jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema='public' AND (table_name='ai_model_config' OR table_name LIKE 'assistant_%') ORDER BY table_name",String.class))
                .containsExactly("ai_model_config","assistant_action","assistant_history","assistant_run","assistant_step");
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name IN ('ai_model_config','assistant_action','assistant_run','assistant_step','assistant_history') AND (column_name LIKE '%output%' OR column_name LIKE '%response%' OR column_name LIKE '%result%')",String.class)).isEmpty();
        assertThat(count(jdbc,"assistant_action")).isEqualTo(5);assertThat(count(jdbc,"ai_model_config")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT enabled FROM ai_model_config WHERE config_key='default'",Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM assistant_action a JOIN permissions p ON p.permission_code=a.permission_key WHERE p.component_code='ASSISTANT'",Long.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='public' AND table_name IN ('ai_model_config','assistant_action','assistant_run','assistant_step','assistant_history') AND column_name IN ('created_at','updated_at','recorded_at') AND datetime_precision=6",Long.class)).isEqualTo(9);
    }

    @Test void upgradeRetiresOnlyLegacyPrivateDataAndKeepsExistingAccountsRolesAndPermissions() {
        var jdbc=AuthTestDatabase.createLegacy();var account=account(jdbc,"upgrade@example.com");
        jdbc.update("INSERT INTO ai_chat_pages(page_id,owner_user_id,tenant_id,name,created_at,updated_at) VALUES(1,?,?,'Old chat',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",account.userId(),account.tenantId());
        jdbc.update("INSERT INTO ai_chat_messages(message_id,page_id,sender_role,content,created_at,message_order) VALUES(1,1,'USER','Legacy private text',CURRENT_TIMESTAMP,1)");
        jdbc.update("INSERT INTO ai_chat_preferences(owner_user_id,tenant_id,selected_page_id) VALUES(?,?,1)",account.userId(),account.tenantId());
        jdbc.update("INSERT INTO ai_support_turns(page_id,request_id,revision,request_fingerprint,user_message_id,response_json,created_at) VALUES(1,?,1,?,1,'legacy output',CURRENT_TIMESTAMP)",UUID.randomUUID().toString(),"0".repeat(64));
        long users=count(jdbc,"users"),roles=count(jdbc,"roles"),members=count(jdbc,"user_roles"),grants=count(jdbc,"role_permissions");
        var bookPermissions=jdbc.queryForList("SELECT permission_id FROM permissions WHERE component_code='BOOKS' ORDER BY permission_id",Long.class);
        AssistantMigrationTestSupport.applyCurrent(jdbc);AssistantMigrationTestSupport.applyCurrent(jdbc);
        assertThat(count(jdbc,"users")).isEqualTo(users);assertThat(count(jdbc,"roles")).isEqualTo(roles);assertThat(count(jdbc,"user_roles")).isEqualTo(members);assertThat(count(jdbc,"role_permissions")).isEqualTo(grants);
        assertThat(jdbc.queryForList("SELECT permission_id FROM permissions WHERE component_code='BOOKS' ORDER BY permission_id",Long.class)).isEqualTo(bookPermissions);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='public' AND table_name IN ('ai_support_turns','ai_chat_messages','ai_chat_preferences','ai_chat_pages')",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM api_endpoints WHERE path_pattern LIKE '/api/ai-help/%' OR path_pattern LIKE '/api/ai-support/%'",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM permissions WHERE permission_code IN ('AI_HELP.VIEW','AI_HELP.CHAT')",Long.class)).isZero();
        assertThat(count(jdbc,"assistant_run")).isZero();assertThat(count(jdbc,"assistant_history")).isZero();
    }

    @Test void retirementRetainsLegacyNamedPermissionsAndGrantsWhenAnotherRouteStillUsesThem() {
        var jdbc=AuthTestDatabase.createLegacy();var account=account(jdbc,"shared-acl@example.com");
        long role=jdbc.queryForObject("SELECT role_id FROM roles WHERE tenant_id=?",Long.class,account.tenantId());
        jdbc.update("INSERT INTO api_endpoints(service_code,http_method,path_pattern,description,is_public,is_active,created_at) VALUES('BOOK_SEARCH','GET','/api/ai-support/shared-retained','Shared existing route',FALSE,TRUE,CURRENT_TIMESTAMP)");
        long endpoint=jdbc.queryForObject("SELECT endpoint_id FROM api_endpoints WHERE path_pattern='/api/ai-support/shared-retained'",Long.class);
        jdbc.update("INSERT INTO endpoint_permissions(endpoint_id,permission_id,created_at) SELECT ?,permission_id,CURRENT_TIMESTAMP FROM permissions WHERE permission_code='AI_HELP.CHAT'",endpoint);
        jdbc.update("INSERT INTO role_permissions(tenant_id,role_id,permission_id,is_explicit,created_at,updated_at) SELECT ?,?,permission_id,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM permissions WHERE permission_code IN ('AI_HELP.VIEW','AI_HELP.CHAT')",account.tenantId(),role);
        AssistantMigrationTestSupport.applyCurrent(jdbc);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM permissions WHERE permission_code IN ('AI_HELP.VIEW','AI_HELP.CHAT')",Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions rp JOIN permissions p ON p.permission_id=rp.permission_id WHERE rp.role_id=? AND p.component_code='AI_HELP'",Long.class,role)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM endpoint_permissions WHERE endpoint_id=?",Long.class,endpoint)).isEqualTo(1);
    }

    @Test void retirementRetainsChatAndItsGrantsWhenAnotherPermissionReferencesIt() {
        var jdbc=AuthTestDatabase.createLegacy();var account=account(jdbc,"dependent-acl@example.com");
        long role=jdbc.queryForObject("SELECT role_id FROM roles WHERE tenant_id=?",Long.class,account.tenantId());
        jdbc.update("INSERT INTO permissions(component_code,permission_code,display_name,permission_kind,prerequisite_permission_id,description,is_active,is_delegable,created_at) SELECT 'AI_HELP','AI_HELP.SHARED_REFERENCE','Retained shared permission','ACTION',permission_id,'Existing shared FK reference',TRUE,FALSE,CURRENT_TIMESTAMP FROM permissions WHERE permission_code='AI_HELP.CHAT'");
        jdbc.update("INSERT INTO role_permissions(tenant_id,role_id,permission_id,is_explicit,created_at,updated_at) SELECT ?,?,permission_id,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM permissions WHERE permission_code IN ('AI_HELP.VIEW','AI_HELP.CHAT','AI_HELP.SHARED_REFERENCE')",account.tenantId(),role);
        AssistantMigrationTestSupport.applyCurrent(jdbc);AssistantMigrationTestSupport.applyCurrent(jdbc);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM permissions WHERE permission_code IN ('AI_HELP.VIEW','AI_HELP.CHAT','AI_HELP.SHARED_REFERENCE')",Long.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions rp JOIN permissions p ON p.permission_id=rp.permission_id WHERE rp.role_id=? AND p.component_code='AI_HELP'",Long.class,role)).isEqualTo(3);
    }

    @Test void historyReferencesTheSameRunAndBothConfirmedOrdersAndStepsAreUnique() {
        var jdbc=AuthTestDatabase.create();var account=account(jdbc,"history-fk@example.com");
        long first=run(jdbc,account.userId(),account.tenantId()),second=run(jdbc,account.userId(),account.tenantId());
        long firstStep=step(jdbc,first,1),secondStep=step(jdbc,second,1),another=step(jdbc,first,2);
        assertThatThrownBy(()->history(jdbc,first,secondStep,1)).isInstanceOf(DataIntegrityViolationException.class);
        history(jdbc,first,firstStep,1);
        assertThatThrownBy(()->history(jdbc,first,firstStep,2)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->history(jdbc,first,another,1)).isInstanceOf(DataIntegrityViolationException.class);
        history(jdbc,first,another,2);history(jdbc,second,secondStep,1);
        assertThat(count(jdbc,"assistant_history")).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM assistant_history WHERE action_input IS NULL",Long.class)).isEqualTo(3);
    }

    @Test void requestStateOrderVersionAndConfigurationReferencesAreConstrained() {
        var jdbc=AuthTestDatabase.create();var account=account(jdbc,"constraints@example.com");
        long run=run(jdbc,account.userId(),account.tenantId());String key=jdbc.queryForObject("SELECT request_key FROM assistant_run WHERE id=?",String.class,run);
        assertThatThrownBy(()->jdbc.update("INSERT INTO assistant_run(request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request) SELECT request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request FROM assistant_run WHERE request_key=?",key)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE assistant_run SET status='INVENTED' WHERE id=?",run)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->step(jdbc,run,0)).isInstanceOf(DataIntegrityViolationException.class);
        long step=step(jdbc,run,1);
        assertThatThrownBy(()->step(jdbc,run,1)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE assistant_step SET status='DISPATCHING' WHERE id=?",step)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE assistant_step SET action_version=999 WHERE id=?",step)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("DELETE FROM assistant_action WHERE action_key='OPEN_HOME' AND version=1")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("DELETE FROM ai_model_config WHERE config_key='default'")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void rerunsPreserveOperatorDisabledDefinitionsAndOnlyOwnerPurgeCascadesOwnedHistory() {
        var jdbc=AuthTestDatabase.create();var account=account(jdbc,"cascade@example.com");
        jdbc.update("UPDATE assistant_action SET enabled=FALSE WHERE action_key='VIEW_PDF'");
        jdbc.update("UPDATE ai_model_config SET model_name='Configured model' WHERE config_key='default'");
        AssistantMigrationTestSupport.applyCurrent(jdbc);
        assertThat(jdbc.queryForObject("SELECT enabled FROM assistant_action WHERE action_key='VIEW_PDF'",Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT model_name FROM ai_model_config WHERE config_key='default'",String.class)).isEqualTo("Configured model");
        jdbc.update("INSERT INTO users(display_name,primary_email,status,security_version,created_at,updated_at) VALUES('Disposable owner','disposable-owner@example.com','ACTIVE',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        long disposable=jdbc.queryForObject("SELECT user_id FROM users WHERE primary_email='disposable-owner@example.com'",Long.class);
        long owned=run(jdbc,disposable,account.tenantId()),retained=run(jdbc,account.userId(),account.tenantId());
        history(jdbc,owned,step(jdbc,owned,1),1);history(jdbc,retained,step(jdbc,retained,1),1);
        jdbc.update("DELETE FROM users WHERE user_id=?",disposable);
        assertThat(count(jdbc,"assistant_run")).isEqualTo(1);assertThat(count(jdbc,"assistant_step")).isEqualTo(1);assertThat(count(jdbc,"assistant_history")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT id FROM assistant_run",Long.class)).isEqualTo(retained);
    }

    private TenantProvisioningService.ProvisionedAccount account(JdbcTemplate jdbc,String email) {return new TenantProvisioningService(jdbc,Clock.systemUTC(),AuthTestDatabase.storage()).create("INDIVIDUAL",null,email,"User",null,null,true);}
    private long count(JdbcTemplate jdbc,String table) {return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    private long run(JdbcTemplate jdbc,long user,long tenant) {
        jdbc.update("INSERT INTO assistant_run(request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request,status) SELECT ?,?,?,id,'{}' FORMAT JSON,'Open home','RUNNING' FROM ai_model_config WHERE config_key='default'",UUID.randomUUID().toString(),user,tenant);
        return jdbc.queryForObject("SELECT MAX(id) FROM assistant_run",Long.class);
    }
    private long step(JdbcTemplate jdbc,long run,int order) {
        jdbc.update("INSERT INTO assistant_step(run_id,step_no,action_key,action_version,arguments,status) VALUES(?,?,'OPEN_HOME',1,'{}' FORMAT JSON,'SUCCEEDED')",run,order);
        return jdbc.queryForObject("SELECT MAX(id) FROM assistant_step",Long.class);
    }
    private void history(JdbcTemplate jdbc,long run,long step,int order) {jdbc.update("INSERT INTO assistant_history(run_id,step_id,action_order,action_label,action_input) VALUES(?,?,?,'Home page opened',NULL)",run,step,order);}
}
