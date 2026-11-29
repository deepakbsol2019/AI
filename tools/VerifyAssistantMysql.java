import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Verifies only newly created scratch schemas. The configured application DB is read-only. */
class VerifyAssistantMysql {
 static final List<String> BASE=List.of("users","tenants","tenant_memberships","roles","permissions","api_endpoints","endpoint_permissions","user_roles","role_permissions");
 static final String CURRENT="20261129_global_assistant.sql", RETIRE="20261129_retire_legacy_assistant.sql";
 static int assertions;
 static String resolve(String value) {
  if(value.startsWith("${")&&value.endsWith("}")){String body=value.substring(2,value.length()-1);int split=body.indexOf(':');String found=System.getenv(split<0?body:body.substring(0,split));return found!=null?found:split<0?"":body.substring(split+1);}return value;
 }
 static String setting(Properties p,String key,String env){String value=System.getenv(env);return value==null?resolve(p.getProperty(key,"")):value;}
 static void sql(Connection c,String text)throws SQLException {try(var command=c.createStatement()){command.execute(text);}}
 static long count(Connection c,String text)throws SQLException {try(var command=c.createStatement();var rows=command.executeQuery(text)){rows.next();return rows.getLong(1);}}
 static void expect(boolean good,String label){if(!good)throw new IllegalStateException("Check failed: "+label);assertions++;}
 static void rejected(Connection c,String text,String label)throws SQLException {try{sql(c,text);}catch(SQLException expected){assertions++;return;}throw new IllegalStateException("Constraint did not reject "+label);}
 static List<String> statements(String input) {
  var result=new ArrayList<String>();var pending=new StringBuilder();String delimiter=";";
  for(String line:input.split("\\R")) {
   if(line.stripLeading().startsWith("--"))continue;
   if(line.strip().toUpperCase(Locale.ROOT).startsWith("DELIMITER ")){if(!pending.toString().isBlank())throw new IllegalArgumentException("Unfinished SQL before delimiter");delimiter=line.strip().substring(10).strip();continue;}
   pending.append(line).append('\n');String body=pending.toString().stripTrailing();
   if(body.endsWith(delimiter)){String statement=body.substring(0,body.length()-delimiter.length()).strip();if(!statement.isBlank())result.add(statement);pending.setLength(0);}
  }
  if(!pending.toString().isBlank())throw new IllegalArgumentException("Unterminated migration");return result;
 }
 static void migration(Connection c,String name)throws Exception {for(String statement:statements(Files.readString(Path.of("src/main/resources/db/manual",name))))sql(c,statement);}
 static void seed(Connection c)throws SQLException {
  sql(c,"INSERT INTO users(user_id,display_name,primary_email,email_verified_at,status,created_at,updated_at) VALUES(1001,'Assistant fixture','assistant-fixture@example.test',UTC_TIMESTAMP(6),'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
  sql(c,"INSERT INTO tenants(tenant_id,tenant_type,login_policy,owner_user_id,tenant_code,display_name,status,created_at,updated_at) VALUES(1001,'INDIVIDUAL','PASSWORD',1001,'ASSISTANT_FIXTURE','Assistant fixture','ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
  sql(c,"INSERT INTO tenant_memberships(membership_id,tenant_id,user_id,status,joined_at,created_at,updated_at) VALUES(1001,1001,1001,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
  sql(c,"INSERT INTO roles(role_id,tenant_id,role_code,display_name,is_system,status,created_at,updated_at) VALUES(1001,1001,'SUPER_USER','Super User',TRUE,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
  sql(c,"INSERT INTO user_roles(tenant_id,membership_id,role_id,granted_at) VALUES(1001,1001,1001,UTC_TIMESTAMP(6))");
  sql(c,"INSERT INTO permissions(component_code,permission_code,display_name,permission_kind,is_active,is_delegable,created_at) VALUES('BOOKS','BOOKS.VIEW','View books','VIEW',TRUE,TRUE,UTC_TIMESTAMP(6))");
 }
 static void prove(Connection c)throws SQLException {
  expect(count(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('ai_model_config','assistant_action','assistant_run','assistant_step','assistant_history')")==5,"five tables");
  expect(count(c,"SELECT COUNT(*) FROM assistant_action")==5,"five registered seeds");
  expect(count(c,"SELECT COUNT(*) FROM ai_model_config WHERE enabled=FALSE")==1,"configuration disabled before verification");
  expect(count(c,"SELECT COUNT(*) FROM permissions WHERE component_code='ASSISTANT'")==7,"existing ACL entries");
  rejected(c,"UPDATE assistant_action SET description='Rewritten unused version' WHERE action_key='SEARCH_BOOKS' AND version=1","registered contract immutability before first use");
  expect(count(c,"SELECT COUNT(*) FROM role_permissions rp JOIN permissions p ON p.permission_id=rp.permission_id WHERE rp.role_id=1001 AND p.component_code='ASSISTANT'")==7,"Super Admin assistant grants");
  expect(count(c,"SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='assistant_history' AND constraint_name='fk_assistant_history_same_run' AND ((column_name='run_id' AND referenced_column_name='run_id') OR (column_name='step_id' AND referenced_column_name='id'))")==2,"actual same-run composite FK columns");
  expect(count(c,"SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND table_name='assistant_history' AND constraint_name='fk_assistant_history_run' AND column_name='run_id' AND referenced_table_name='assistant_run'")==1,"direct history run FK retained");
  sql(c,"INSERT INTO assistant_run(id,request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request) SELECT 1,'00000000-0000-4000-8000-000000000001',1001,1001,id,'{}','Open Home' FROM ai_model_config");
  sql(c,"INSERT INTO assistant_run(id,request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request) SELECT 2,'00000000-0000-4000-8000-000000000002',1001,1001,id,'{}','Second request' FROM ai_model_config");
  rejected(c,"INSERT INTO assistant_run(request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request) SELECT '00000000-0000-4000-8000-000000000001',1001,1001,id,'{}','Duplicate' FROM ai_model_config","request UUID uniqueness");
  rejected(c,"UPDATE assistant_run SET status='INVALID' WHERE id=1","run state");
  sql(c,"INSERT INTO assistant_step(id,run_id,step_no,action_key,action_version,arguments) VALUES(1,1,1,'OPEN_HOME',1,'{}')");
  rejected(c,"INSERT INTO assistant_step(run_id,step_no,action_key,action_version,arguments) VALUES(1,0,'OPEN_HOME',1,'{}')","positive planned order");
  rejected(c,"INSERT INTO assistant_step(run_id,step_no,action_key,action_version,arguments) VALUES(1,2,'OPEN_HOME',99,'{}')","action composite foreign key");
  rejected(c,"INSERT INTO assistant_step(run_id,step_no,action_key,action_version,arguments) VALUES(1,1,'OPEN_HOME',1,'{}')","planned order uniqueness");
  rejected(c,"UPDATE assistant_step SET status='INVALID' WHERE id=1","step state");
  rejected(c,"INSERT INTO assistant_history(run_id,step_id,action_order,action_label) VALUES(1,1,1,'Home opened')","planned is not completed");
  sql(c,"UPDATE assistant_step SET status='SUCCEEDED',started_at=UTC_TIMESTAMP(6),finished_at=UTC_TIMESTAMP(6) WHERE id=1");
  rejected(c,"INSERT INTO assistant_history(run_id,step_id,action_order,action_label) VALUES(2,1,1,'Wrong run')","same-run completed history");
  sql(c,"INSERT INTO assistant_history(run_id,step_id,action_order,action_label) VALUES(1,1,1,'Home opened')");
  rejected(c,"INSERT INTO assistant_history(run_id,step_id,action_order,action_label) VALUES(1,1,2,'Repeated acknowledgment')","one history per step");
  rejected(c,"UPDATE assistant_history SET action_label='Changed' WHERE run_id=1","append-only update");
  rejected(c,"DELETE FROM assistant_history WHERE run_id=1","append-only delete");
  rejected(c,"UPDATE assistant_action SET handler_key='arbitrary.code' WHERE action_key='OPEN_HOME' AND version=1","used contract immutability");
  sql(c,"UPDATE assistant_action SET enabled=FALSE WHERE action_key='OPEN_HOME' AND version=1");
  rejected(c,"DELETE FROM assistant_action WHERE action_key='OPEN_HOME' AND version=1","referenced version deletion");
  expect(count(c,"SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name IN ('assistant_run','assistant_step','assistant_history') AND (column_name LIKE '%result%' OR column_name LIKE '%response%' OR column_name LIKE '%output%')")==0,"no output columns");
  expect(count(c,"SELECT COUNT(*) FROM assistant_run WHERE ABS(TIMESTAMPDIFF(SECOND,created_at,UTC_TIMESTAMP(6)))<10")==2,"server UTC defaults");
  sql(c,"INSERT INTO users(user_id,display_name,primary_email,email_verified_at,status,created_at,updated_at) VALUES(1002,'Purge fixture','purge-fixture@example.test',UTC_TIMESTAMP(6),'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
  sql(c,"INSERT INTO assistant_action(action_key,version,description,input_schema,executor,handler_key,enabled) VALUES('PURGE_FIXTURE',1,'Disabled schema fixture','{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}','FRONTEND','fixture.disabled',FALSE)");
  sql(c,"INSERT INTO assistant_run(id,request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request) SELECT 3,'00000000-0000-4000-8000-000000000003',1002,1001,id,'{}','Purge fixture' FROM ai_model_config");
  sql(c,"INSERT INTO assistant_step(id,run_id,step_no,action_key,action_version,arguments,status) VALUES(3,3,1,'PURGE_FIXTURE',1,'{}','SUCCEEDED')");
  sql(c,"INSERT INTO assistant_history(run_id,step_id,action_order,action_label) VALUES(3,3,1,'Home opened')");
  sql(c,"DELETE FROM users WHERE user_id=1002");
  expect(count(c,"SELECT COUNT(*) FROM assistant_history WHERE run_id=3")==0,"account cascade preserves purge workflow");
  expect(count(c,"SELECT COUNT(*) FROM assistant_step WHERE action_key='PURGE_FIXTURE'")==0,"owner purge leaves no step references");
  rejected(c,"UPDATE assistant_action SET description='Rewritten after owner purge' WHERE action_key='PURGE_FIXTURE' AND version=1","contract remains immutable after owner purge");
 }
 static void staleSnapshot(Connection snapshot,Connection writer)throws SQLException {
  snapshot.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);snapshot.setAutoCommit(false);
  try {
   expect(count(snapshot,"SELECT COUNT(*) FROM assistant_step WHERE action_key='VIEW_PDF'")==0,"old action snapshot established");
   sql(writer,"INSERT INTO assistant_step(id,run_id,step_no,action_key,action_version,arguments,status) VALUES(4,2,1,'VIEW_PDF',1,'{\"bookId\":7}','SUCCEEDED')");
   rejected(snapshot,"UPDATE assistant_action SET handler_key='arbitrary.code' WHERE action_key='VIEW_PDF' AND version=1","used contract under stale repeatable-read snapshot");
   sql(snapshot,"INSERT INTO assistant_history(run_id,step_id,action_order,action_label) VALUES(2,4,1,'PDF viewer opened')");
   expect(count(snapshot,"SELECT COUNT(*) FROM assistant_history WHERE step_id=4")==1,"completed history guard uses current state under stale snapshot");
  } finally {snapshot.rollback();snapshot.setAutoCommit(true);}
 }
 public static void main(String[] args)throws Exception {
  if(args.length!=0)throw new IllegalArgumentException("This verifier accepts no database target argument.");
  var settings=new Properties();try(var input=Files.newInputStream(Path.of("src/main/resources/application.properties"))){settings.load(input);}
  Path local=Path.of("target/local-user-runtime.properties");if(Files.exists(local))try(var input=Files.newInputStream(local)){settings.load(input);}
  String url=setting(settings,"spring.datasource.url","SPRING_DATASOURCE_URL");URI uri=URI.create(url.substring(5));
  if(!url.startsWith("jdbc:mysql://")||!Set.of("localhost","127.0.0.1","::1").contains(uri.getHost()))throw new IllegalStateException("Only configured loopback MySQL is supported.");
  for(var address:InetAddress.getAllByName(uri.getHost()))if(!address.isLoopbackAddress())throw new IllegalStateException("Non-loopback database address");
  String credentialsUser=setting(settings,"spring.datasource.username","SPRING_DATASOURCE_USERNAME"), credentialsPassword=setting(settings,"spring.datasource.password","SPRING_DATASOURCE_PASSWORD");
  String suffix="connectTimeout=8000&socketTimeout=30000&sslMode=REQUIRED&tlsVersions=TLSv1.2&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
  url+=(url.contains("?")?"&":"?")+suffix;
  var definitions=new LinkedHashMap<String,String>();
  try(var source=DriverManager.getConnection(url,credentialsUser,credentialsPassword)) {
   source.setReadOnly(true);for(String table:BASE)try(var s=source.createStatement();var rows=s.executeQuery("SHOW CREATE TABLE `"+table+"`")){rows.next();definitions.put(table,rows.getString(2));}
  }
  String authority=uri.getRawAuthority(), stamp=DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withZone(ZoneOffset.UTC).format(Instant.now());
  try(var admin=DriverManager.getConnection("jdbc:mysql://"+authority+"/?"+suffix,credentialsUser,credentialsPassword)) {
   for(String mode:List.of("clean","upgrade")) {
    String schema="book_assistant_verify_"+stamp+"_"+mode;
    if(!schema.matches("book_assistant_verify_[0-9]{14}_(clean|upgrade)"))throw new IllegalStateException("Unsafe scratch schema name");
    sql(admin,"CREATE DATABASE `"+schema+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    try(var scratch=DriverManager.getConnection("jdbc:mysql://"+authority+"/"+schema+"?"+suffix,credentialsUser,credentialsPassword)) {
     for(String ddl:definitions.values())sql(scratch,ddl);seed(scratch);
     if(mode.equals("upgrade")) {
      migration(scratch,"20261128_persistent_chats.sql");migration(scratch,"20261128_super_user_file_ai_permissions.sql");migration(scratch,"20261128_ai_support_integration.sql");
      sql(scratch,"INSERT INTO permissions(component_code,permission_code,display_name,permission_kind,prerequisite_permission_id,description,is_active,is_delegable,created_at) SELECT 'AI_HELP','AI_HELP.SHARED_DEPENDENT','Shared dependent fixture','ACTION',permission_id,'Preserve referenced shared ACL',TRUE,FALSE,UTC_TIMESTAMP(6) FROM permissions WHERE permission_code='AI_HELP.CHAT'");
      sql(scratch,"INSERT INTO ai_chat_pages(page_id,owner_user_id,tenant_id,name,created_at,updated_at) VALUES(1,1001,1001,'Disposable legacy fixture',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
      sql(scratch,"INSERT INTO ai_chat_messages(page_id,sender_role,content,created_at,message_order) VALUES(1,'USER','Synthetic legacy input',UTC_TIMESTAMP(6),1)");
     }
     migration(scratch,CURRENT);migration(scratch,RETIRE);migration(scratch,CURRENT);migration(scratch,RETIRE);prove(scratch);
     try(var writer=DriverManager.getConnection("jdbc:mysql://"+authority+"/"+schema+"?"+suffix,credentialsUser,credentialsPassword)) { staleSnapshot(scratch,writer); }
     migration(scratch,CURRENT);migration(scratch,RETIRE);
     expect(count(scratch,"SELECT COUNT(*) FROM assistant_action WHERE action_key='OPEN_HOME' AND version=1 AND enabled=FALSE")==1,"rerun preserves revoked used action");
     expect(count(scratch,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('ai_chat_pages','ai_chat_messages','ai_chat_preferences','ai_support_turns')")==0,"legacy tables retired");
     expect(count(scratch,"SELECT COUNT(*) FROM permissions WHERE component_code='AI_HELP'")==(mode.equals("upgrade")?3:0),"obsolete ACL retired while referenced shared ACL remains");
     if(mode.equals("upgrade"))expect(count(scratch,"SELECT COUNT(*) FROM role_permissions rp JOIN permissions p ON p.permission_id=rp.permission_id WHERE role_id=1001 AND p.permission_code IN ('AI_HELP.CHAT','AI_HELP.VIEW')")==2,"shared prerequisite grants preserved");
     System.out.println("Verified isolated MySQL "+mode+" migration, rerun, constraints and triggers.");
    } finally {sql(admin,"DROP DATABASE `"+schema+"`");}
   }
  } catch(SQLException failure){System.err.println("MySQL verification failed: SQLState="+failure.getSQLState()+", code="+failure.getErrorCode()+", detail="+failure.getMessage());throw failure;}
  System.out.println("Assertions passed="+assertions+". Configured application database was read-only; scratch databases removed.");
 }
}
