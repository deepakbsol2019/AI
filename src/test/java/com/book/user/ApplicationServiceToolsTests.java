package com.book.user;

import java.time.Instant;
import java.util.Map;
import com.book.ai.tools.ApplicationServiceTools;
import com.book.ai.dto.ApplicationToolRequests;
import com.book.download.service.DownloadService;
import com.book.spreadsheet.api.SpreadsheetReadService;
import com.book.tools.ServiceToolAccess;
import com.book.upload.service.BookUploadStatusService;
import com.book.upload.service.FileManagementService;
import com.book.user.security.UserPrincipal;
import com.book.user.service.RoleManagementService;
import com.book.user.service.TenantUserCreationService;
import com.book.user.service.UserDeletionService;
import com.book.user.service.UserManagementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ApplicationServiceToolsTests {
    ServiceToolAccess access=mock(ServiceToolAccess.class);
    BookUploadStatusService uploads=mock(BookUploadStatusService.class);
    FileManagementService files=mock(FileManagementService.class);
    DownloadService downloads=mock(DownloadService.class);
    SpreadsheetReadService spreadsheets=mock(SpreadsheetReadService.class);
    UserManagementService users=mock(UserManagementService.class);
    TenantUserCreationService creation=mock(TenantUserCreationService.class);
    UserDeletionService deletion=mock(UserDeletionService.class);
    RoleManagementService roles=mock(RoleManagementService.class);
    UserPrincipal actor=new UserPrincipal(7,8,9,10,1,1,1,"trusted");
    ApplicationServiceTools tools=new ApplicationServiceTools(access,uploads,files,downloads,spreadsheets,users,creation,deletion,roles);

    @BeforeEach void identity() { when(access.require(anyString(),anyString())).thenReturn(actor); }

    @Test void exposesUniqueDescribedSchemasWithoutCallerIdentityOrCredentialInputs() {
        var callbacks=MethodToolCallbackProvider.builder().toolObjects(tools).build().getToolCallbacks();
        assertThat(callbacks).hasSize(26);
        assertThat(callbacks).extracting(callback->callback.getToolDefinition().name()).doesNotHaveDuplicates();
        for(var callback:callbacks) {
            assertThat(callback.getToolDefinition().description()).isNotBlank();
            assertThat(callback.getToolDefinition().inputSchema()).doesNotContain("password","accessToken","authorizationFingerprint","sessionId","actor");
        }
        for(var method:ApplicationServiceTools.class.getDeclaredMethods()) {
            if(method.getAnnotation(Tool.class)==null)continue;
            for(var parameter:method.getParameters())assertThat(parameter.getAnnotation(ToolParam.class)).as(method.getName()).isNotNull();
        }
    }

    @Test void unauthorizedRequestNeverInvokesTheUnderlyingManagementService() {
        when(access.require("POST","/api/user/users")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));
        assertThatThrownBy(()->tools.createManagedUser(new ApplicationToolRequests.CreateUser("person@example.com","Person",8L,null)))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(creation);
    }

    @Test void generatedSchemasRequireBusinessInputAndPermitOmittingOptionalServiceFields() {
        var callbacks=MethodToolCallbackProvider.builder().toolObjects(tools).build().getToolCallbacks();
        var json=JsonMapper.builder().build();
        for(var callback:callbacks) {
            String name=callback.getToolDefinition().name();
            if(!name.equals("createManagedUser") && !name.equals("createApplicationRole"))continue;
            var input=json.readTree(callback.getToolDefinition().inputSchema()).path("properties").path("input");
            var required=new java.util.HashSet<String>();input.path("required").forEach(value->required.add(value.asText()));
            if(name.equals("createManagedUser"))assertThat(required).containsExactlyInAnyOrder("email","displayName");
            else assertThat(required).containsExactlyInAnyOrder("name","permissionIds");
            assertThat(required).doesNotContain("tenantId","roleId","systemRole","version","description");
        }
    }

    @Test void creationReusesTheExistingFlowAndReturnsNoEnrollmentMessageOrEmail() {
        var input=new TenantUserCreationService.Create("person@example.com","Person",8L,null);
        when(creation.create(actor,input)).thenReturn(new TenantUserCreationService.Created(99,"person@example.com","Person","Tenant","ORGANIZATION","PENDING","Secret must never enter model context"));
        assertThat(tools.createManagedUser(new ApplicationToolRequests.CreateUser(input.email(),input.displayName(),input.tenantId(),input.roleId())))
                .isEqualTo(new ApplicationServiceTools.CreatedUser(99,"PENDING"));
        var order=inOrder(access,creation);order.verify(access).require("POST","/api/user/users");order.verify(creation).create(actor,input);
    }

    @Test void preservesTheConfirmedDeletionPreviewAndReportsActualPendingJob() {
        var confirmation=new UserManagementService.Confirm("current-version","TENANT_PURGE",3,"DELETE TENANT 8");
        when(deletion.request(actor,99,confirmation)).thenReturn(new UserDeletionService.Job(123,8,99,"TENANT_PURGE","PENDING",false,0,"internal /storage/path",Instant.EPOCH));
        var result=tools.hardDeleteManagedUser(99L,confirmation);
        assertThat(result.status()).isEqualTo("PENDING");assertThat(result.databasePurged()).isFalse();assertThat(result.hasError()).isTrue();
        assertThat(result.toString()).doesNotContain("/storage/path");
        verify(access).require("POST","/api/user/users/99/hard-delete");verify(deletion).request(actor,99,confirmation);
    }

    @Test void returnsAuthenticatedBinaryLinksOnlyAfterTheActualServiceValidatesAvailability() {
        when(downloads.downloadBook(21L)).thenReturn(new byte[]{1,2,3});
        assertThat(tools.openWholeBook(21L)).isEqualTo(new ApplicationServiceTools.Artifact("/api/read/book?bookId=21","book-21.pdf","application/pdf",3L,"AVAILABLE"));
        when(spreadsheets.download(8,31L,41L)).thenReturn(new SpreadsheetReadService.Binary(new byte[]{4,5},"sheet.csv","text/csv"));
        assertThat(tools.downloadSpreadsheetFile(31L,41L).url()).isEqualTo("/api/spreadsheets/31/sheets/41/download");
        verify(access).require("GET","/api/read/book");verify(access).require("GET","/api/spreadsheets/31/sheets/41/download");
        when(downloads.downloadBook(22L)).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        assertThatThrownBy(()->tools.openWholeBook(22L)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void rejectsMissingIdsAndNullPayloadsWithoutGuessingOrExecutingTheOperation() {
        assertThatThrownBy(()->tools.updateManagedUser(null,new UserManagementService.Edit("Name","v")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("positive userId");
        assertThatThrownBy(()->tools.updateManagedUser(99L,null)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("edited user details");
        assertThatThrownBy(()->tools.fileDeletionCapabilities("books",null)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(users,files);
    }

    @Test void managedReceiptsOmitInternalExceptionMessagesAndStoragePaths() {
        when(files.managedStatus(21)).thenReturn(Map.of("book_upload_id",21L,"fileName","book.pdf","bookName","Book","status","failed","state","FAILED","message","internal /storage/path","createdAt",Instant.EPOCH));
        assertThat(tools.manageableUploadStatus(21L).toString()).doesNotContain("/storage/path");
        verify(access).require("GET","/api/files/manage/21");
    }
}
