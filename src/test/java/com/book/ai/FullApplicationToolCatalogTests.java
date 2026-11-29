package com.book.ai;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.book.ai.service.ChatService;
import com.book.ai.service.impl.BookRetrievalServiceImpl;
import com.book.ai.service.impl.ToolConfirmationServiceImpl;
import com.book.ai.support.AiTokenBudget;
import com.book.ai.tools.ApplicationServiceTools;
import com.book.ai.tools.ApplicationToolRegistry;
import com.book.tools.ServiceToolAccess;
import com.book.user.security.UserPrincipal;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

class FullApplicationToolCatalogTests {
    @Test void allRealServiceToolDefinitionsAreUniqueAndFitTheDefaultSupportContext() throws Exception {
        try(var context=new AnnotationConfigApplicationContext()) {
            for(Class<?> type:List.of(com.book.search.service.impl.SearchServiceImpl.class,
                    com.book.download.service.impl.DownloadServiceImpl.class,com.book.download.service.BookReaderService.class,
                    com.book.metadata.service.BookMetadataService.class,com.book.upload.service.UploadedFileDeletionService.class,
                    com.book.spreadsheet.api.SpreadsheetReadService.class,com.book.upload.service.BookUploadStatusService.class,
                    com.book.user.service.OwnProfileService.class,com.book.user.service.UserManagementService.class,
                    com.book.user.service.RoleManagementService.class,com.book.user.service.TenantUserCreationService.class,
                    com.book.user.service.SessionService.class,com.book.user.service.MfaService.class,
                    com.book.user.service.PasswordService.class,com.book.user.service.CredentialMailService.class,
                    ApplicationServiceTools.class,BookRetrievalServiceImpl.class))register(context,type);
            context.refresh();
            var json=JsonMapper.builder().build();var access=mock(ServiceToolAccess.class);
            when(access.require(anyString(),anyString())).thenReturn(new UserPrincipal(1,1,1,1,1,1,1,"fixture"));
            var registry=new ApplicationToolRegistry(context,access,mock(ChatService.class),new ToolConfirmationServiceImpl(Clock.systemUTC(),json),json);
            assertThat(registry.names()).hasSize(51).contains("searchBookContext","deletePdf","hardDeleteManagedUser","createApplicationRole","currentProfile");
            var callbacks=registry.open(1,1).callbacks();
            int definitions=callbacks.stream().mapToInt(callback->AiTokenBudget.estimate(callback.getToolDefinition().inputSchema()+callback.getToolDefinition().description())+24).sum();
            String prompt=new ClassPathResource("service_tool_call.st").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(definitions+AiTokenBudget.estimate(prompt)+1000).as("Full real tool catalog, system prompt and simple message must fit with output/results reserve")
                    .isLessThan(24000);
            for(var callback:callbacks)assertThat(json.readTree(callback.getToolDefinition().inputSchema()).isObject()).isTrue();
        }
    }
    private static <T> void register(AnnotationConfigApplicationContext context,Class<T> type){context.registerBean(type.getName(),type,()->mock(type));}
}
