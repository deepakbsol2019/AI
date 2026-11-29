package com.book.tools;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.book.retrieval.BookRetrievalServiceImpl;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import tools.jackson.databind.json.JsonMapper;

/** Business tool metadata remains available independently of either assistant implementation. */
class ReusableToolPreservationTests {
    @Test void allFiftyOneRetainedToolsKeepTheirNamesAndUsableInputSchemas() throws Exception {
        List<Class<?>> types=List.of(com.book.search.service.impl.SearchServiceImpl.class,
                com.book.download.service.impl.DownloadServiceImpl.class,com.book.download.service.BookReaderService.class,
                com.book.metadata.service.BookMetadataService.class,com.book.upload.service.UploadedFileDeletionService.class,
                com.book.spreadsheet.api.SpreadsheetReadService.class,com.book.upload.service.BookUploadStatusService.class,
                com.book.user.service.OwnProfileService.class,com.book.user.service.UserManagementService.class,
                com.book.user.service.RoleManagementService.class,com.book.user.service.TenantUserCreationService.class,
                com.book.user.service.SessionService.class,com.book.user.service.MfaService.class,
                com.book.user.service.PasswordService.class,com.book.user.service.CredentialMailService.class,
                ApplicationServiceTools.class,BookRetrievalServiceImpl.class);
        var names=new ArrayList<String>(); var json=JsonMapper.builder().build();
        for(Class<?> type:types) {
            if(Arrays.stream(type.getMethods()).noneMatch(method -> method.isAnnotationPresent(org.springframework.ai.tool.annotation.Tool.class))) continue;
            var callbacks=MethodToolCallbackProvider.builder().toolObjects(mock(type)).build().getToolCallbacks();
            for(var callback:callbacks) {
                var definition=callback.getToolDefinition(); names.add(definition.name());
                assertThat(definition.description()).isNotBlank();
                assertThat(json.readTree(definition.inputSchema()).path("type").asText()).isEqualTo("object");
            }
        }
        assertThat(names).hasSize(51).doesNotHaveDuplicates()
                .contains("searchBookContext","deletePdf","hardDeleteManagedUser","createApplicationRole","currentProfile");
    }
}
