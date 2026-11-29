import static com.book.assistant.AssistantModels.*;
import com.book.assistant.*;
import com.book.user.AuthTestDatabase;
import java.util.*;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Optional live-provider checks with synthetic, tenant-scoped H2 records; no application DB access. */
public class VerifyAssistantProvider {
 public static void main(String[] args) {
  if(args.length>1 || args.length==1 && !Set.of("STRUCTURED_JSON","NATIVE_TOOLS").contains(args[0]))throw new IllegalArgumentException("Optional tool mode: STRUCTURED_JSON or NATIVE_TOOLS");
  String mode=args.length==0?"STRUCTURED_JSON":args[0];
  var jdbc=AuthTestDatabase.create();
  jdbc.execute("CREATE TABLE provider_fixture_books(book_id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,book_name VARCHAR(255) NOT NULL)");
  jdbc.update("INSERT INTO provider_fixture_books VALUES(7001,1001,'XYZ Mathematics')");
  jdbc.update("INSERT INTO provider_fixture_books VALUES(7002,1001,'Java Programming')");
  var repository=new AssistantRepository(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()));
  var configured=repository.model("default");
  var model=new ModelConfig(configured.id(),configured.configKey(),configured.provider(),configured.adapterKey(),configured.modelName(),configured.baseUrl(),null,mode,Map.of(),Map.of("temperature",0,"num_predict",768,"num_ctx",16384),false);
  var adapter=new OllamaAssistantAdapter(new StandardEnvironment());
  var verified=adapter.verify(model);
  check(Boolean.TRUE.equals(verified.get("verified")),"adapter mode verification");
  var actions=repository.actions();
  var first=adapter.next(model,actions,"Show the XYZ PDF",Map.of("page","/"),List.of());
  check(first.action()!=null && first.action().actionKey().equals("SEARCH_BOOKS"),"named PDF resolves records through search first (decision="+(first.action()!=null?first.action().actionKey():first.question()!=null?"WAITING_USER":"DONE")+")");
  String query=Objects.toString(first.action().arguments().get("query"),"");
  check(query.toLowerCase(Locale.ROOT).contains("xyz"),"search query contains the requested title");
  var records=jdbc.queryForList("SELECT book_id,book_name FROM provider_fixture_books WHERE tenant_id=? AND LOWER(book_name) LIKE ?",1001,"%xyz%").stream()
   .map(row->new BookChoice(((Number)row.get("book_id")).longValue(),row.get("book_name").toString())).toList();
  var observations=List.<Map<String,Object>>of(Map.of("actionKey","SEARCH_BOOKS","status","SUCCEEDED","query",query,"records",records));
  var next=adapter.next(model,actions,"Show the XYZ PDF",Map.of("page","/"),observations);
  check(next.action()!=null && next.action().actionKey().equals("VIEW_PDF") && next.action().arguments().get("bookId") instanceof Number id && id.longValue()==records.getFirst().bookId(),"PDF uses the actual authorized fixture ID without extra view actions");
  var home=adapter.next(model,actions,"Open the Home page",Map.of("page","/user/profile"),List.of());
  check(home.action()!=null && home.action().actionKey().equals("OPEN_HOME"),"Home selects its registered action");
  String javaRequest="I want to view the Java book";
  var csvContext=Map.<String,Object>of("page","/","pageTitle","Book library","activeTab","CSV / Excel");
  var javaSearch=adapter.next(model,actions,javaRequest,csvContext,List.of());
  check(javaSearch.action()!=null && javaSearch.action().actionKey().equals("SEARCH_BOOKS"),"view a book without the word PDF searches actual records from the CSV tab");
  String javaQuery=Objects.toString(javaSearch.action().arguments().get("query"),"");
  check(javaQuery.toLowerCase(Locale.ROOT).contains("java"),"book-view query contains the requested Java title");
  var javaRecords=jdbc.queryForList("SELECT book_id,book_name FROM provider_fixture_books WHERE tenant_id=? AND LOWER(book_name) LIKE ?",1001,"%java%").stream()
   .map(row->new BookChoice(((Number)row.get("book_id")).longValue(),row.get("book_name").toString())).toList();
  var javaView=adapter.next(model,actions,javaRequest,csvContext,List.of(Map.of("actionKey","SEARCH_BOOKS","status","SUCCEEDED","query",javaQuery,"records",javaRecords)));
  check(javaView.action()!=null && javaView.action().actionKey().equals("VIEW_PDF") && javaView.action().arguments().get("bookId") instanceof Number javaId && javaId.longValue()==7002,"view Java book selects its actual PDF viewer ID");
  // Provider output remains untrusted. Hidden-action denial is tested through the real HTTP
  // security/service boundary, rather than assuming the model will always obey advertisement.
  var schemas=new AssistantSchema();
  schemas.validate(actions.stream().filter(action->action.actionKey().equals(first.action().actionKey())).findFirst().orElseThrow().inputSchema(),first.action().arguments());
  schemas.validate(actions.stream().filter(action->action.actionKey().equals(next.action().actionKey())).findFirst().orElseThrow().inputSchema(),next.action().arguments());
  schemas.validate(actions.stream().filter(action->action.actionKey().equals(javaSearch.action().actionKey())).findFirst().orElseThrow().inputSchema(),javaSearch.action().arguments());
  schemas.validate(actions.stream().filter(action->action.actionKey().equals(javaView.action().actionKey())).findFirst().orElseThrow().inputSchema(),javaView.action().arguments());
  System.out.println("Live "+model.provider()+"/"+model.modelName()+" "+mode+": 9 action-selection checks passed; synthetic H2 records only, no UI action executed.");
 }
 static void check(boolean value,String label){if(!value)throw new IllegalStateException("Live-provider check failed: "+label);}
}
