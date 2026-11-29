package com.book.ai.service.impl;

import com.book.ai.dto.SupportChatResponse.Confirmation;
import com.book.ai.service.ToolConfirmationService;
import com.book.user.security.UserPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Approval is trusted UI input bound to one exact operation, never a value supplied by the model. */
@Service
public class ToolConfirmationServiceImpl implements ToolConfirmationService {
    private record Pending(long user,long tenant,long page,long revision,String tool,String arguments,Instant expires,String requiredPhrase) { }
    private final ConcurrentHashMap<String,Pending> pending=new ConcurrentHashMap<>();
    private final Clock clock;
    private final ObjectMapper json;
    public ToolConfirmationServiceImpl(Clock clock,ObjectMapper json){this.clock=clock;this.json=json;}
    @Override public Confirmation issue(UserPrincipal actor,long page,long revision,String tool,Map<String,Object> arguments) {
        return issue(actor,page,revision,tool,arguments,null,null);
    }
    @Override public Confirmation issue(UserPrincipal actor,long page,long revision,String tool,Map<String,Object> arguments,String warning,String requiredPhrase) {
        pending.entrySet().removeIf(entry->!entry.getValue().expires().isAfter(clock.instant()));
        if(pending.size()>=2048)throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Too many pending actions. Wait before requesting another action.");
        String token=UUID.randomUUID()+"-"+UUID.randomUUID();
        String canonical=canonical(arguments);
        pending.put(SupportConversationServiceImpl.digest(token),new Pending(actor.userId(),actor.tenantId(),page,revision,tool,canonical,clock.instant().plusSeconds(300),requiredPhrase));
        String details=json.writeValueAsString(arguments);
        String summary="Run "+tool+" with "+(details.length()>3000?details.substring(0,3000)+"…":details)+"? Review the exact target and changes before confirming.";
        @SuppressWarnings("unchecked") Map<String,Object> snapshot=json.readValue(details,Map.class);
        return new Confirmation(token,tool,java.util.Collections.unmodifiableMap(snapshot),warning==null?summary:warning,requiredPhrase);
    }
    @Override public void consume(UserPrincipal actor,long page,long revision,String tool,Map<String,Object> arguments,String token) {
        consume(actor,page,revision,tool,arguments,token,null);
    }
    @Override public void consume(UserPrincipal actor,long page,long revision,String tool,Map<String,Object> arguments,String token,String confirmationText) {
        String key=token==null?"":SupportConversationServiceImpl.digest(token);
        Pending value=pending.get(key);
        if(value==null || !value.expires().isAfter(clock.instant()) || value.user()!=actor.userId() || value.tenant()!=actor.tenantId()
                || value.page()!=page || value.revision()!=revision || !value.tool().equals(tool) || !value.arguments().equals(canonical(arguments)))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"This confirmation expired or does not match the current user, chat and exact action. Request a fresh review.");
        if(value.requiredPhrase()!=null && !value.requiredPhrase().equals(confirmationText))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter the exact deletion confirmation phrase in the review form.");
        if(!pending.remove(key,value))throw new ResponseStatusException(HttpStatus.CONFLICT,"This confirmation was already used. Reload the conversation before taking another action.");
    }
    private String canonical(Object value){return json.writeValueAsString(sort(value));}
    private Object sort(Object value) {
        if(value instanceof Map<?,?> map){var sorted=new TreeMap<String,Object>();map.forEach((key,item)->sorted.put(key.toString(),sort(item)));return sorted;}
        if(value instanceof java.util.List<?> list)return list.stream().map(this::sort).toList();
        return value;
    }
}
