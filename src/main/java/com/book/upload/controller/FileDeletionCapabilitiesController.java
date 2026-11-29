package com.book.upload.controller;

import java.util.List;
import java.util.Map;
import com.book.tools.ServiceToolAccess;
import com.book.upload.service.FileDeletionPolicy;
import com.book.upload.service.FileManagementService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** Display hints and managed receipts share the same service boundary as AI tools. */
@RestController
public class FileDeletionCapabilitiesController {
    private final FileManagementService service;

    @Autowired
    public FileDeletionCapabilitiesController(FileManagementService service) { this.service=service; }

    /** Retains the existing direct-construction contract for isolated policy tests. */
    public FileDeletionCapabilitiesController(JdbcTemplate jdbc,ServiceToolAccess access,FileDeletionPolicy policy) {
        this(new FileManagementService(jdbc,access,policy));
    }

    @GetMapping("/api/files/delete-capabilities")
    public Map<Long,Boolean> capabilities(@RequestParam String kind,@RequestParam List<Long> ids) {
        return service.capabilities(kind,ids);
    }

    public record ManagedPage(List<Map<String,Object>> content,long totalElements,long totalPages,int number,int size) { }

    @GetMapping("/api/files/manage")
    public ManagedPage manage(@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        var result=service.manage(page,size);
        return new ManagedPage(result.content(),result.totalElements(),result.totalPages(),result.number(),result.size());
    }

    @GetMapping("/api/files/manage/{uploadId}")
    public Map<String,Object> managedStatus(@PathVariable long uploadId) { return service.managedStatus(uploadId); }
}