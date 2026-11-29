package com.book.ai.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.book.ai.service.AiBookSupportService;
import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import com.book.ai.service.SupportConversationService;
import org.springframework.http.ProblemDetail;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("api")
public class AiBookSupportController {

	private final AiBookSupportService aiBookSupportService;
    private final SupportConversationService conversations;

	@org.springframework.beans.factory.annotation.Autowired
	public AiBookSupportController(AiBookSupportService aiBookSupportService,SupportConversationService conversations) {
		this.aiBookSupportService=aiBookSupportService;this.conversations=conversations;
	}
	public AiBookSupportController(AiBookSupportService aiBookSupportService) {
		this(aiBookSupportService,null);
	}
	@GetMapping("/ai-support/chat")
	public ResponseEntity<?> chatWithAiSupport(@RequestBody String chatMsg){
		return new ResponseEntity<>(aiBookSupportService.bookRagPipeline(chatMsg),HttpStatus.OK);
	}

    @PostMapping(value="/ai-support/chat",consumes="application/json",produces="application/json")
    public SupportChatResponse chat(@RequestBody SupportChatRequest request){return aiBookSupportService.chat(request);}

    @GetMapping("/ai-support/pages/{pageId}/processing")
    public SupportConversationService.Processing processing(@PathVariable long pageId){return conversations.processing(pageId);}

    public record Recover(long revision) { }
    @PostMapping(value="/ai-support/pages/{pageId}/recover",consumes="application/json",produces="application/json")
    public SupportConversationService.Recovery recover(@PathVariable long pageId,@RequestBody Recover request){
        return conversations.recover(pageId,request.revision());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ProblemDetail> failure(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(ProblemDetail.forStatusAndDetail(failure.getStatusCode(),
                failure.getReason()==null?"The support request could not complete.":failure.getReason()));
    }
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class})
    public ResponseEntity<ProblemDetail> databaseFailure() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The conversation database is unavailable. No successful completion is being reported. Reload before retrying an action."));
    }
}
