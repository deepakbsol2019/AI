package com.book.ai.tools;

import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse.*;
import com.book.ai.service.BookRetrievalService;
import com.book.ai.service.ChatService;
import com.book.ai.service.ToolConfirmationService;
import com.book.ai.support.AiTokenBudget;
import com.book.tools.ServiceToolAccess;
import com.book.user.security.TenantContext;
import com.book.user.security.UserPrincipal;
import java.lang.reflect.Method;
import java.util.*;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.ai.tool.support.ToolDefinitions;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Reuses existing annotated service operations; every callback has a fresh identity and a bounded result. */
@Component
public class ApplicationToolRegistry {
    private static final Set<String> READS=Set.of("searchBooks","searchBookContext","downloadBook","downloadTopics","readBookTopics",
            "listSpreadsheets","inspectSpreadsheet","readSpreadsheetRows","inspectUploadStatus","currentProfile","currentPermissions",
            "findUsers","inspectUserAccess","inspectRoles","inspectPermissionCatalog","currentManagementCapabilities","currentSessionStatus",
            "currentMfaStatus","loginGuidance","credentialDeliveryReadiness","myUploadHistory","fileDeletionCapabilities","manageableUploads",
            "manageableUploadStatus","openWholeBook","downloadSpreadsheetFile","spreadsheetDataExport","userCreationOptions","userCreationTenants",
            "assignableUserRoles","previewManagedUserDeletion","userDeletionJobs","inspectUserDeletionJob","roleOrganizations","getApplicationRole");
    private record Entry(Object bean,Method method,ToolDefinition definition) { }
    private record Outcome(String status,Object result,String message) { }
    private final ApplicationContext beans;
    private final ServiceToolAccess access;
    private final ChatService chats;
    private final ToolConfirmationService confirmations;
    private final ObjectMapper json;
    private volatile Map<String,Entry> catalog;
    public ApplicationToolRegistry(ApplicationContext beans,ServiceToolAccess access,ChatService chats,ToolConfirmationService confirmations,ObjectMapper json) {
        this.beans=beans;this.access=access;this.chats=chats;this.confirmations=confirmations;this.json=json;
    }
    public Session open(long pageId,long revision) {
        UserPrincipal actor=access.require("POST","/api/ai-support/chat");
        return new Session(actor,SecurityContextHolder.getContext().getAuthentication(),TenantContext.isSuperUser(),pageId,revision);
    }
    public Set<String> names(){return entries().keySet();}
    private Map<String,Entry> entries() {
        if(catalog!=null)return catalog;
        synchronized(this) {
            if(catalog!=null)return catalog;
            var found=new TreeMap<String,Entry>();
            for(String beanName:beans.getBeanDefinitionNames()) {
                Class<?> type=beans.getType(beanName);
                if(type==null || !type.getName().startsWith("com.book."))continue;
                for(Method method:ClassUtils.getUserClass(type).getDeclaredMethods()) {
                    if(method.getAnnotation(Tool.class)==null)continue;
                    ToolDefinition definition=ToolDefinitions.from(method);
                    if(found.putIfAbsent(definition.name(),new Entry(beans.getBean(beanName),method,definition))!=null)
                        throw new IllegalStateException("Duplicate application tool: "+definition.name());
                }
            }
            catalog=Collections.unmodifiableMap(found);return catalog;
        }
    }
    public final class Session {
        private final UserPrincipal actor;
        private final Authentication authentication;
        private final boolean superUser;
        private final long pageId,revision;
        private final List<ToolResult> results=new ArrayList<>();
        private final List<Source> sources=new ArrayList<>();
        private final List<Artifact> artifacts=new ArrayList<>();
        private Confirmation confirmation;
        private int calls;
        private int resultTokens=8192;
        private boolean changed;
        private Session(UserPrincipal actor,Authentication authentication,boolean superUser,long pageId,long revision) {
            this.actor=actor;this.authentication=authentication;this.superUser=superUser;this.pageId=pageId;this.revision=revision;
        }
        public List<ToolCallback> callbacks(){return entries().values().stream().map(this::callback).toList();}
        public void resultBudget(int tokens){resultTokens=Math.max(256,Math.min(resultTokens,tokens));}
        private ToolCallback callback(Entry entry) {
            return new ToolCallback() {
                @Override public ToolDefinition getToolDefinition(){return entry.definition();}
                // Binary and other returnDirect methods must still permit grounded mixed retrieval/tool answers.
                @Override public ToolMetadata getToolMetadata(){return ToolMetadata.builder().returnDirect(false).build();}
                @Override public String call(String input){return execute(entry.definition().name(),input,null,null);}
                @Override public String call(String input,ToolContext ignored){return call(input);}
            };
        }
        public String action(SupportChatRequest.Action action) {
            return execute(action.tool(),json.writeValueAsString(action.arguments()),action.confirmationToken(),action.confirmationText());
        }
        private synchronized String execute(String name,String input,String token,String confirmationText) {
            // Plain terminal exception deliberately escapes Spring AI's recoverable ToolExecutionException loop.
            if(++calls>12)throw new IllegalStateException("The per-message tool limit was reached. Narrow the request before continuing.");
            Entry entry=entries().get(name);
            if(entry==null)return error(name,"NEEDS_INPUT","Choose an existing registered application tool.");
            try {
                JsonNode arguments=json.readTree(input);
                validate(arguments,json.readTree(entry.definition().inputSchema()),"arguments",0);
                @SuppressWarnings("unchecked") Map<String,Object> values=json.convertValue(arguments,Map.class);
                boolean mutation=!READS.contains(name);
                if(mutation && changed)return error(name,"NEEDS_INPUT","One confirmed change has already run. Review a new action in a new message.");
                if(mutation && pageId<=0)return error(name,"NEEDS_INPUT","Open a persistent chat to review and confirm this change.");
                if(mutation && token==null) {
                    if(confirmation==null) {
                        if(name.equals("softDeleteManagedUser") || name.equals("hardDeleteManagedUser")) {
                            String preview=execute("previewManagedUserDeletion",json.writeValueAsString(Map.of("userId",values.get("userId"),"hard",name.equals("hardDeleteManagedUser"))),null,null);
                            JsonNode plan=json.readTree(preview);
                            if(!"SUCCEEDED".equals(plan.path("status").asText()))return error(name,"NEEDS_INPUT","A current authorized deletion preview is required before review.");
                            plan=plan.path("result");
                            JsonNode proposed=arguments.path("input");
                            if(!plan.path("version").equals(proposed.path("version")) || !plan.path("scope").equals(proposed.path("scope"))
                                    || plan.path("affectedUsers").asInt()!=proposed.path("affectedUsers").asInt() || !plan.path("confirmation").equals(proposed.path("confirmation")))
                                return error(name,"NEEDS_INPUT","The deletion preview changed. Use its current version, scope, affected count and required phrase before requesting review.");
                            String warning=plan.path("explanation").asText()+"\nScope: "+plan.path("scope").asText()+"; affected users: "+plan.path("affectedUsers").asInt()+". Review the complete arguments and type the required phrase before confirming.";
                            confirmation=confirmations.issue(actor,pageId,revision,name,values,warning,plan.path("confirmation").asText());
                        } else confirmation=confirmations.issue(actor,pageId,revision,name,values);
                    }
                    results.add(new ToolResult(name,"CONFIRMATION_REQUIRED","No change was executed. Review the exact action in the application."));
                    return json.writeValueAsString(new Outcome("CONFIRMATION_REQUIRED",null,"The application requires explicit user review. Do not claim success or supply a confirmation token."));
                }
                var previous=SecurityContextHolder.getContext();
                var restored=SecurityContextHolder.createEmptyContext();restored.setAuthentication(authentication);
                try(var ignored=TenantContext.use(actor.tenantId(),actor.userId(),superUser)) {
                    SecurityContextHolder.setContext(restored);
                    java.util.function.Supplier<String> operation=()->{
                        access.require("POST","/api/ai-support/chat");
                        if(mutation)confirmations.consume(actor,pageId,revision,name,values,token,confirmationText);
                        var delegate=MethodToolCallback.builder().toolDefinition(entry.definition()).toolMetadata(ToolMetadata.builder().returnDirect(false).build())
                                .toolObject(entry.bean()).toolMethod(entry.method()).toolCallResultConverter((value,type)->convert(value,name,arguments)).build();
                        String output=delegate.call(input);
                        int tokens=AiTokenBudget.estimate(output);
                        if(tokens>resultTokens)return json.writeValueAsString(new Outcome("SUCCEEDED",null,"Result exceeded the remaining context limit. Request a smaller page or narrower filter; no omitted content is evidence."));
                        resultTokens-=tokens;
                        return output;
                    };
                    String output=pageId>0?chats.inConversation(pageId,revision,operation):operation.get();
                    if(mutation)changed=true;
                    results.add(new ToolResult(name,"SUCCEEDED",mutation?"The application service completed this call.":"The application returned an authorized result."));
                    return output;
                } finally {SecurityContextHolder.setContext(previous);}
            } catch(RuntimeException failure) {
                ResponseStatusException status=findStatus(failure);
                String state=status!=null && status.getStatusCode().value()==400?"NEEDS_INPUT":"FAILED";
                String message=status!=null && status.getStatusCode().value()<500?status.getReason():"The application tool failed. No successful completion was confirmed; check the operation before retrying.";
                return error(name,state,message==null?"This action was not permitted.":message);
            }
        }
        private String convert(Object value,String tool,JsonNode arguments) {
            if(value instanceof BookRetrievalService.Result evidence)for(var source:evidence.sources())
                sources.add(new Source(source.bookId(),source.topicId(),source.title(),source.page(),source.excerpt()));
            if(value instanceof ApplicationServiceTools.Artifact artifact) {
                artifacts.add(new Artifact(artifact.filename(),artifact.url(),artifact.contentType()));
            }
            if(value instanceof byte[] bytes) {
                String path=switch(tool){case "downloadBook"->"/api/download/book-download";case "downloadTopics"->"/api/download/book-topic-download";case "readBookTopics"->"/api/read/topics";default->null;};
                if(path==null)throw new IllegalStateException("No safe artifact route for binary tool.");
                var uri=UriComponentsBuilder.fromPath(path).queryParam("bookId",arguments.path("bookId").asLong());
                if(arguments.path("topicIds").isArray())for(JsonNode id:arguments.path("topicIds"))uri.queryParam("topicIds",id.asLong());
                var artifact=new Artifact("book-"+arguments.path("bookId").asLong()+".pdf",uri.build().toUriString(),"application/pdf");
                artifacts.add(artifact);
                return json.writeValueAsString(new Outcome("SUCCEEDED",artifact,"PDF access and assembly validated ("+bytes.length+" bytes). The user can download through the authenticated application; no file bytes enter the model."));
            }
            return json.writeValueAsString(new Outcome("SUCCEEDED",value,"Actual application service result. A pending job is not completed work."));
        }
        private String error(String name,String status,String message) {
            results.add(new ToolResult(name,status,message));
            return json.writeValueAsString(new Outcome(status,null,message));
        }
        public List<ToolResult> results(){return List.copyOf(results);}
        public List<Source> sources(){return sources.stream().distinct().limit(6).toList();}
        public List<Artifact> artifacts(){return artifacts.stream().distinct().toList();}
        public Confirmation confirmation(){return confirmation;}
        public boolean changed(){return changed;}
        public String status(){return results.stream().anyMatch(item->item.status().equals("FAILED"))?"FAILED":confirmation!=null?"CONFIRMATION_REQUIRED":results.stream().anyMatch(item->item.status().equals("NEEDS_INPUT"))?"NEEDS_INPUT":"COMPLETED";}
    }
    private static ResponseStatusException findStatus(Throwable failure) {
        for(int depth=0;failure!=null && depth<12;depth++,failure=failure.getCause())if(failure instanceof ResponseStatusException status)return status;
        return null;
    }
    private static void validate(JsonNode value,JsonNode schema,String path,int depth) {
        if(depth>16 || value==null)throw invalid(path+" is too deeply nested or missing.");
        JsonNode type=schema.path("type");
        if(value.isNull()) {
            if(type.isArray())for(JsonNode allowed:type)if(allowed.asText().equals("null"))return;
            if(type.asText().equals("null"))return;
            throw invalid(path+" cannot be null.");
        }
        List<String> types=new ArrayList<>();if(type.isArray())type.forEach(item->types.add(item.asText()));else if(type.isTextual())types.add(type.asText());
        if(!types.isEmpty() && types.stream().noneMatch(item->switch(item){case "object"->value.isObject();case "array"->value.isArray();case "string"->value.isTextual();case "integer"->value.isIntegralNumber();case "number"->value.isNumber();case "boolean"->value.isBoolean();default->false;}))
            throw invalid(path+" has an invalid type; expected "+types+".");
        if(schema.path("enum").isArray() && !schema.path("enum").isEmpty()) {
            boolean match=false;for(JsonNode choice:schema.path("enum"))if(choice.equals(value))match=true;
            if(!match)throw invalid(path+" must match one of the documented choices.");
        }
        if(value.isObject()) {
            for(JsonNode required:schema.path("required"))if(!value.has(required.asText()) || value.path(required.asText()).isNull())throw invalid("Provide the required "+path+"."+required.asText()+" value.");
            for(var property:value.properties()) {
                if(!schema.path("properties").has(property.getKey())) {
                    if(schema.path("additionalProperties").isObject()){validate(property.getValue(),schema.path("additionalProperties"),path+"."+property.getKey(),depth+1);continue;}
                    if(schema.path("additionalProperties").isBoolean() && schema.path("additionalProperties").asBoolean())continue;
                    throw invalid("Unknown tool argument "+path+"."+property.getKey()+".");
                }
                if(property.getValue().isNull()) {
                    boolean required=false;for(JsonNode field:schema.path("required"))if(field.asText().equals(property.getKey()))required=true;
                    if(!required)continue;
                }
                validate(property.getValue(),schema.path("properties").path(property.getKey()),path+"."+property.getKey(),depth+1);
            }
        }
        if(value.isArray()){if(value.size()>1000)throw invalid(path+" has too many values.");for(JsonNode item:value)validate(item,schema.path("items"),path+"[]",depth+1);}
        if(value.isTextual() && value.asText().length()>32000)throw invalid(path+" is too long.");
    }
    private static ResponseStatusException invalid(String message){return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);}
}
