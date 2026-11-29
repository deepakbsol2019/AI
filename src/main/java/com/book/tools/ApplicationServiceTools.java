package com.book.tools;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import com.book.tools.dto.ApplicationToolRequests;
import com.book.download.service.DownloadService;
import com.book.tools.ServiceToolAccess;
import com.book.upload.service.BookUploadStatusService;
import com.book.upload.service.FileManagementService;
import com.book.user.service.RoleManagementService;
import com.book.user.service.TenantUserCreationService;
import com.book.user.service.UserDeletionService;
import com.book.user.service.UserManagementService;
import com.book.spreadsheet.api.SpreadsheetReadService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Missing model-facing adapters; shared services retain all validation, transactions and scope rules. */
@Component
public class ApplicationServiceTools {
    private final ServiceToolAccess access;
    private final BookUploadStatusService uploads;
    private final FileManagementService files;
    private final DownloadService downloads;
    private final SpreadsheetReadService spreadsheets;
    private final UserManagementService users;
    private final TenantUserCreationService creation;
    private final UserDeletionService deletion;
    private final RoleManagementService roles;

    public ApplicationServiceTools(ServiceToolAccess access,BookUploadStatusService uploads,FileManagementService files,
            DownloadService downloads,SpreadsheetReadService spreadsheets,UserManagementService users,
            TenantUserCreationService creation,UserDeletionService deletion,RoleManagementService roles) {
        this.access=access;this.uploads=uploads;this.files=files;this.downloads=downloads;this.spreadsheets=spreadsheets;
        this.users=users;this.creation=creation;this.deletion=deletion;this.roles=roles;
    }

    public record Artifact(String url,String filename,String contentType,Long sizeBytes,String status) { }
    public record UploadReceipt(Long uploadId,String fileName,String bookName,String status,String state,Instant createdAt,Instant updatedAt) { }
    public record UploadsPage(List<UploadReceipt> content,long totalElements,long totalPages,int number,int size) { }
    public record CreatedUser(long userId,String status) { }
    public record DeletionJob(long jobId,long tenantId,long userId,String scope,String status,boolean databasePurged,
            int attempts,boolean hasError,Instant updatedAt) { }

    @Tool(description="List the signed-in user's private upload history. Returns safe receipt metadata without internal processing errors or storage paths.")
    public UploadsPage myUploadHistory(
            @ToolParam(description="Zero-based page, default 0.",required=false) Integer page,
            @ToolParam(description="Page size from 1 to 100, default 20.",required=false) Integer size) {
        access.require("GET","/api/my-uploads");
        var result=uploads.history(page==null?0:page,size==null?20:size);
        return new UploadsPage(result.getContent().stream().map(value->new UploadReceipt(value.getBookUploadId(),
                value.getFileName(),value.getBookName(),value.getStatus(),value.getState(),value.getCreatedAt(),value.getUpdatedAt())).toList(),
                result.getTotalElements(),result.getTotalPages(),result.getNumber(),result.getSize());
    }

    @Tool(description="Check deletion capability for existing file IDs. This is a display hint; actual deletion repeats fresh authorization and requires confirmation.")
    public Map<Long,Boolean> fileDeletionCapabilities(
            @ToolParam(description="Exactly books, spreadsheets or uploads.") String kind,
            @ToolParam(description="From 1 to 100 positive IDs from an authorized listing.") List<Long> ids) {
        access.require("GET","/api/files/delete-capabilities");
        if(ids==null || kind==null)throw invalid("Provide a file kind and 1 to 100 IDs.");
        return files.capabilities(kind,ids);
    }

    @Tool(description="List upload receipts in the signed-in user's actual deletion scope: global SUPER_USER, own-tenant ADMIN, or ordinary user's own uploads. Does not authorize downloads.")
    public UploadsPage manageableUploads(
            @ToolParam(description="Zero-based page, default 0.",required=false) Integer page,
            @ToolParam(description="Page size from 1 to 100, default 20.",required=false) Integer size) {
        access.require("GET","/api/files/manage");
        var result=files.manage(page==null?0:page,size==null?20:size);
        return new UploadsPage(result.content().stream().map(ApplicationServiceTools::receipt).toList(),
                result.totalElements(),result.totalPages(),result.number(),result.size());
    }

    @Tool(description="Inspect one upload receipt within the signed-in user's deletion-management scope. Does not expose stored exception details or paths.")
    public UploadReceipt manageableUploadStatus(@ToolParam(description="Positive upload receipt ID from a managed upload listing.") Long uploadId) {
        access.require("GET","/api/files/manage/"+positive(uploadId,"uploadId"));
        return receipt(files.managedStatus(uploadId));
    }

    @Tool(description="Validate access and PDF availability, then return the application's authenticated inline reader URL for one whole book. Does not send PDF bytes to the language model.")
    public Artifact openWholeBook(@ToolParam(description="Positive persisted book ID from an authorized listing.") Long bookId) {
        access.require("GET","/api/read/book");positive(bookId,"bookId");
        byte[] pdf=downloads.downloadBook(bookId);
        return new Artifact("/api/read/book?bookId="+bookId,"book-"+bookId+".pdf","application/pdf",(long)pdf.length,"AVAILABLE");
    }

    @Tool(description="Validate a spreadsheet download through its existing service and return the authenticated download URL. An optional sheet ID downloads only that worksheet. No file bytes enter model context.")
    public Artifact downloadSpreadsheetFile(
            @ToolParam(description="Positive spreadsheet file ID from an authorized listing.") Long fileId,
            @ToolParam(description="Positive worksheet ID belonging to that file; omit for the original upload.",required=false) Long sheetId) {
        positive(fileId,"fileId");if(sheetId!=null)positive(sheetId,"sheetId");
        String path="/api/spreadsheets/"+fileId+(sheetId==null?"":"/sheets/"+sheetId)+"/download";
        var actor=access.require("GET",path);var binary=spreadsheets.download(actor.tenantId(),fileId,sheetId);
        return new Artifact(path,binary.filename(),binary.contentType(),(long)binary.bytes().length,"AVAILABLE");
    }

    @Tool(description="Validate a worksheet's raw-data export and provide its existing authenticated JSON stream URL. Use readSpreadsheetRows for bounded row analysis; this only prepares a stream link and does not claim export completion.")
    public Artifact spreadsheetDataExport(
            @ToolParam(description="Positive spreadsheet file ID.") Long fileId,
            @ToolParam(description="Positive worksheet ID belonging to the file.") Long sheetId) {
        positive(fileId,"fileId");positive(sheetId,"sheetId");
        String path="/api/internal/spreadsheets/"+fileId+"/sheets/"+sheetId+"/data";
        var actor=access.require("GET",path);spreadsheets.data(actor.tenantId(),fileId,sheetId);
        return new Artifact(path,"sheet-"+sheetId+".json","application/json",null,"READY_TO_STREAM");
    }

    @Tool(description="Read allowed user-creation options and role choices for an authorized tenant. Omit tenantId for the current tenant; selecting another tenant requires existing SUPER_USER access.")
    public TenantUserCreationService.Options userCreationOptions(@ToolParam(description="Optional authorized tenant ID.",required=false) Long tenantId) {
        var actor=access.require("GET","/api/user/users/create-options");
        return creation.options(actor,tenantId);
    }

    @Tool(description="List active tenants the signed-in manager may select when creating a user. Preserves the existing user-create capability and tenant policy.")
    public List<TenantUserCreationService.Options> userCreationTenants() {
        return creation.tenants(access.require("GET","/api/user/users/create-tenants"));
    }

    @Tool(description="Create a user through the existing validated invitation flow. This sends enrollment email and requires explicit confirmation of the exact supplied details. Returns only persisted user ID and status; never credentials.")
    public CreatedUser createManagedUser(@ToolParam(description="User-supplied email and displayName, optional authorized tenantId and roleId. Ask for missing values; never invent account details.") ApplicationToolRequests.CreateUser input) {
        var actor=access.require("POST","/api/user/users");required(input,"user details");
        var created=creation.create(actor,new TenantUserCreationService.Create(input.email(),input.displayName(),input.tenantId(),input.roleId()));
        return new CreatedUser(created.userId(),created.status());
    }

    @Tool(description="Edit only an existing user's display name, using the current version obtained from inspectUserAccess. Requires confirmation of the exact target and change.")
    public UserManagementService.Details updateManagedUser(
            @ToolParam(description="Positive existing user ID.") Long userId,
            @ToolParam(description="User-supplied displayName and current version from authorized user details.") UserManagementService.Edit input) {
        var actor=access.require("PUT","/api/user/users/"+positive(userId,"userId"));required(input,"edited user details");
        return users.edit(actor,userId,input);
    }

    @Tool(description="Activate an existing inactive user using existing SUPER_USER policy. Requires exact confirmation; resumeTenant must be explicitly selected when applicable, and version must come from current details.")
    public UserManagementService.Details activateManagedUser(
            @ToolParam(description="Positive existing user ID.") Long userId,
            @ToolParam(description="Current version and explicit resumeTenant choice.") UserManagementService.Activate input) {
        var actor=access.require("POST","/api/user/users/"+positive(userId,"userId")+"/activate");required(input,"activation details");
        return users.activate(actor,userId,input);
    }

    @Tool(description="Read roles that may be assigned to this existing user under the current SUPER_USER and tenant policy.")
    public List<UserManagementService.Role> assignableUserRoles(@ToolParam(description="Positive existing user ID.") Long userId) {
        return users.assignable(access.require("GET","/api/user/users/"+positive(userId,"userId")+"/assignable-roles"),userId);
    }

    @Tool(description="Replace an existing user's assigned roles using authorized role IDs and the current user version. Requires confirmation of the complete desired role list; an explicit empty list removes all roles.")
    public UserManagementService.Details assignManagedUserRoles(
            @ToolParam(description="Positive existing user ID.") Long userId,
            @ToolParam(description="Complete explicitly selected roleIds and current version from authorized user details.") UserManagementService.Assign input) {
        var actor=access.require("PUT","/api/user/users/"+positive(userId,"userId")+"/roles");required(input,"role assignment");
        return users.assign(actor,userId,input);
    }

    @Tool(description="Preview actual user-deletion scope, affected-user count, warning, current version and required confirmation phrase. Preview does not mutate data. Show the full warning and ask the user to confirm before requesting deletion.")
    public UserManagementService.Preview previewManagedUserDeletion(
            @ToolParam(description="Positive existing user ID.") Long userId,
            @ToolParam(description="Explicitly choose true for permanent deletion or false for soft deactivation.") boolean hard) {
        return users.preview(access.require("GET","/api/user/users/"+positive(userId,"userId")+"/deletion-preview"),userId,hard);
    }

    @Tool(description="Soft-delete/deactivate exactly the scope shown by previewManagedUserDeletion. Requires explicit user confirmation and the unchanged preview fields, including the user's exact required phrase. A tenant preview may deactivate every tenant user.")
    public String softDeleteManagedUser(
            @ToolParam(description="Positive user ID from the confirmed preview.") Long userId,
            @ToolParam(description="Unchanged preview version, scope and affectedUsers, plus confirmation phrase explicitly supplied by the user.") UserManagementService.Confirm input) {
        var actor=access.require("POST","/api/user/users/"+positive(userId,"userId")+"/soft-delete");required(input,"confirmed deletion preview");
        users.softDelete(actor,userId,input);return "The confirmed deactivation completed successfully.";
    }

    @Tool(description="Request permanent user/tenant deletion only after showing its preview and obtaining the exact user-supplied confirmation phrase. Returns job status; PENDING is not completed deletion. Existing protected-account and cleanup rules remain enforced.")
    public DeletionJob hardDeleteManagedUser(
            @ToolParam(description="Positive user ID from the confirmed permanent-deletion preview.") Long userId,
            @ToolParam(description="Unchanged preview version, scope and affectedUsers, and the phrase explicitly supplied by the user.") UserManagementService.Confirm input) {
        var actor=access.require("POST","/api/user/users/"+positive(userId,"userId")+"/hard-delete");required(input,"confirmed permanent-deletion preview");
        return job(deletion.request(actor,userId,input));
    }

    @Tool(description="List deletion jobs visible to the signed-in manager. Job status distinguishes pending work, cleanup failure and actual completion. Internal exception messages are omitted.")
    public List<DeletionJob> userDeletionJobs() {
        return deletion.list(access.require("GET","/api/user/users/jobs")).stream().map(ApplicationServiceTools::job).toList();
    }

    @Tool(description="Inspect an authorized deletion job by its persisted ID. Returns actual job state without internal error details.")
    public DeletionJob inspectUserDeletionJob(@ToolParam(description="Positive persisted deletion-job ID.") Long jobId) {
        return job(deletion.get(access.require("GET","/api/user/users/jobs/"+positive(jobId,"jobId")),jobId));
    }

    @Tool(description="Retry an existing failed user-deletion job using current SUPER_USER policy. Requires explicit confirmation of the job and its deletion scope; a queued retry is not completed deletion.")
    public DeletionJob retryUserDeletion(@ToolParam(description="Positive failed job ID from an authorized job listing.") Long jobId) {
        return job(deletion.retry(access.require("POST","/api/user/users/jobs/"+positive(jobId,"jobId")+"/retry"),jobId));
    }

    @Tool(description="List organizations available to the signed-in role manager. Retains the current role-view scope and permission ceiling.")
    public List<RoleManagementService.Organization> roleOrganizations() {
        return roles.organizations(access.require("GET","/api/user/roles/organizations"));
    }

    @Tool(description="Inspect one application role and its grants in an authorized tenant. Omit tenantId for the current tenant.")
    public RoleManagementService.Role getApplicationRole(
            @ToolParam(description="Positive existing role ID.") Long roleId,
            @ToolParam(description="Optional authorized tenant ID.",required=false) Long tenantId) {
        return roles.get(access.require("GET","/api/user/roles/"+positive(roleId,"roleId")),tenantId,roleId);
    }

    @Tool(description="Create a role using existing grant ceilings and tenant policy. Requires explicit confirmation of the exact name, tenant and complete permission IDs. Never creates SUPER_USER; existing reserved ADMIN creation restrictions apply.")
    public RoleManagementService.Role createApplicationRole(@ToolParam(description="User-selected tenantId, name, description and permissionIds; systemRole may only follow existing authorized reserved-role creation rules.") ApplicationToolRequests.RoleInput input) {
        var actor=access.require("POST","/api/user/roles");required(input,"role details");
        return roles.create(actor,roleInput(input));
    }

    @Tool(description="Update one role through existing grant-ceiling and optimistic-version checks. Requires explicit confirmation of all desired permission IDs and name; current version must come from getApplicationRole.")
    public RoleManagementService.Role updateApplicationRole(
            @ToolParam(description="Positive existing role ID.") Long roleId,
            @ToolParam(description="Authorized tenantId, name, description, complete permissionIds and current version. Omit systemRole for updates.") ApplicationToolRequests.RoleInput input) {
        var actor=access.require("PUT","/api/user/roles/"+positive(roleId,"roleId"));required(input,"role details");
        if(input.version()==null)throw invalid("Provide the current role version from getApplicationRole before updating.");
        return roles.update(actor,roleId,roleInput(input));
    }

    @Tool(description="Assign an existing role to an existing tenant membership using current service scope and grant ceilings. Requires explicit confirmation; never guesses a membership ID or changes a protected SUPER_USER.")
    public String assignApplicationRole(
            @ToolParam(description="Positive existing role ID.") Long roleId,
            @ToolParam(description="Positive existing target membership ID, distinct from user ID.") Long membershipId,
            @ToolParam(description="Optional authorized tenant ID.",required=false) Long tenantId) {
        var actor=access.require("PUT","/api/user/roles/"+positive(roleId,"roleId")+"/members/"+positive(membershipId,"membershipId"));
        roles.assign(actor,tenantId,roleId,membershipId,false);return "The confirmed role assignment completed successfully.";
    }

    @Tool(description="Remove an existing role from an existing tenant membership through current scope and protected-account checks. Requires explicit confirmation of role, membership and tenant.")
    public String removeApplicationRole(
            @ToolParam(description="Positive existing role ID.") Long roleId,
            @ToolParam(description="Positive existing target membership ID, distinct from user ID.") Long membershipId,
            @ToolParam(description="Optional authorized tenant ID.",required=false) Long tenantId) {
        var actor=access.require("DELETE","/api/user/roles/"+positive(roleId,"roleId")+"/members/"+positive(membershipId,"membershipId"));
        roles.assign(actor,tenantId,roleId,membershipId,true);return "The confirmed role removal completed successfully.";
    }

    private static long positive(Long value,String name) {
        if(value==null || value<=0)throw invalid("Provide a positive "+name+" from an authorized listing.");return value;
    }
    private static RoleManagementService.Write roleInput(ApplicationToolRequests.RoleInput input) {
        return new RoleManagementService.Write(input.tenantId(),input.name(),input.description(),input.permissionIds(),input.version(),input.systemRole());
    }
    private static void required(Object value,String name) { if(value==null)throw invalid("Provide "+name+"."); }
    private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST,message); }
    private static UploadReceipt receipt(Map<String,Object> value) {
        return new UploadReceipt(((Number)value.get("book_upload_id")).longValue(),(String)value.get("fileName"),
                (String)value.get("bookName"),(String)value.get("status"),(String)value.get("state"),
                timestamp(value.get("createdAt")),timestamp(value.get("updatedAt")));
    }
    private static Instant timestamp(Object value) {
        return value instanceof Instant instant?instant:value instanceof java.sql.Timestamp sql?sql.toInstant():null;
    }
    private static DeletionJob job(UserDeletionService.Job value) {
        return new DeletionJob(value.jobId(),value.tenantId(),value.userId(),value.scope(),value.status(),
                value.databasePurged(),value.attempts(),value.error()!=null,value.updatedAt());
    }
}
