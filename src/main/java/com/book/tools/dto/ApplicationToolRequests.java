package com.book.tools.dto;

import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

/** Tool schema metadata for optional service fields; application validation stays in the shared services. */
public final class ApplicationToolRequests {
    private ApplicationToolRequests() { }

    public record CreateUser(
            @ToolParam(description="Required email supplied by the user.") String email,
            @ToolParam(description="Required display name supplied by the user.") String displayName,
            @ToolParam(description="Authorized target tenant; omit for the current tenant.",required=false) Long tenantId,
            @ToolParam(description="Explicitly selected assignable role; omit for no initial role.",required=false) Long roleId) { }

    public record RoleInput(
            @ToolParam(description="Authorized target tenant; omit for the current tenant.",required=false) Long tenantId,
            @ToolParam(description="Required role display name supplied by the user.") String name,
            @ToolParam(description="Optional role description; omit to clear it.",required=false) String description,
            @ToolParam(description="Complete explicitly selected permission IDs, including prerequisites.") List<Long> permissionIds,
            @ToolParam(description="Current authorized role version, required for updates and omitted for creation.",required=false) Long version,
            @ToolParam(description="Omit for ordinary role creation and all updates. Reserved ADMIN creation requires existing SUPER_USER policy.",required=false) String systemRole) { }
}
