package com.book.upload.service;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import com.book.storage.TenantStoragePaths;
import com.book.tools.ServiceToolAccess;
import com.book.user.security.TenantContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Delete exact persisted locators before committing metadata removal. A failure retains the
 * metadata as a durable retry manifest; retrying the same ID tolerates already removed files.
 * Filesystem work is deliberately not described as transactional or reversible.
 */
@Service
public class UploadedFileDeletionService {
    private final JdbcTemplate jdbc;
    private final TenantStoragePaths storage;
    private final TransactionTemplate tx;
    private final ServiceToolAccess access;
    private final FileDeletionPolicy policy;
    public UploadedFileDeletionService(JdbcTemplate jdbc, TenantStoragePaths storage,
            PlatformTransactionManager manager, ServiceToolAccess access, FileDeletionPolicy policy) {
        this.jdbc=jdbc; this.storage=storage; this.tx=new TransactionTemplate(manager); this.access=access; this.policy=policy;
    }

    @Tool(description="Delete a completed PDF by its unique book ID, including topics and stored artifacts. SUPER_USER has global scope, reserved ADMIN has own-tenant scope, and other permitted roles require own uploader identity within their tenant. Retry the same ID if cleanup fails.")
    public void deletePdf(@ToolParam(description="Unique positive book ID from the library") long bookId) {
        var scope=policy.scope(access.require("DELETE", "/api/books/"+bookId));
        deleteFile("PDF",bookId,scope);
    }
    @Tool(description="Delete a completed CSV or Excel upload by unique file ID, including worksheets, imported rows and artifacts. SUPER_USER may delete globally, reserved ADMIN within its tenant, and other permitted roles only their own uploads in their tenant. Retry the same ID after cleanup failure.")
    public void deleteSpreadsheet(@ToolParam(description="Unique positive spreadsheet file ID") long fileId) {
        var scope=policy.scope(access.require("DELETE", "/api/spreadsheets/"+fileId));
        deleteFile("SHEET",fileId,scope);
    }
    @Tool(description="Delete a completed or failed upload by its unique receipt ID and clean associated data/artifacts. Enforces current global SUPER_USER, own-tenant reserved ADMIN, or permitted own-uploader scope. Retry the same ID after cleanup failure.")
    public void deleteUpload(@ToolParam(description="Unique positive upload receipt ID from My Uploads") long uploadId) {
        var scope=policy.scope(access.require("DELETE", "/api/uploads/"+uploadId));
        if(uploadId<=0)throw invalid();
        run(()->purge(scope,uploadId,null,0));
    }
    private void deleteFile(String kind,long id,FileDeletionPolicy.Scope scope) {
        if(id<=0)throw invalid();
        run(()->{
            String query=kind.equals("PDF")?"SELECT book_upload_id FROM pdf_file_details WHERE book_id=?":"SELECT upload_id FROM spreadsheet_file_details WHERE file_id=?";
            List<Long> ids=scope.global()?jdbc.queryForList(query,Long.class,id):jdbc.queryForList(query+" AND tenant_id=?",Long.class,id,scope.tenantId());
            if(ids.size()!=1 || ids.getFirst()==null)throw missing();
            purge(scope,ids.getFirst(),kind,id);
        });
    }
    private void run(Runnable operation) {
        try {tx.executeWithoutResult(status->operation.run());}
        catch(DataAccessException | TransactionException failure) {throw retryable();}
    }
    private void purge(FileDeletionPolicy.Scope scope,long upload,String expectedKind,long expectedId) {
        String receiptQuery="SELECT * FROM pdf_file_status WHERE book_upload_id=?";
        var hints=scope.global()?jdbc.queryForList(receiptQuery,upload):jdbc.queryForList(receiptQuery+" AND tenant_id=?",upload,scope.tenantId());
        if(hints.size()!=1)throw missing();
        var hint=hints.getFirst();
        if(hint.get("tenant_id")==null)throw new ResponseStatusException(HttpStatus.CONFLICT,"This legacy upload has no assigned tenant storage scope; migrate its ownership before deletion.");
        scope.require(number(hint,"tenant_id"),nullableNumber(hint,"uploader_user_id"));
        // Reserve and delete always take this global-account row before receipt locks. Uploader
        // provenance is immutable and survives account removal; an absent old account needs no lock.
        long uploader=nullableNumber(hint,"uploader_user_id");
        if(uploader>0)jdbc.queryForList("SELECT user_id FROM users WHERE user_id=? FOR UPDATE",Long.class,uploader);
        var receipts=scope.global()?jdbc.queryForList(receiptQuery+" FOR UPDATE",upload)
                :jdbc.queryForList(receiptQuery+" AND tenant_id=? FOR UPDATE",upload,scope.tenantId());
        if(receipts.size()!=1)throw missing();
        var receipt=receipts.getFirst();
        if(receipt.get("tenant_id")==null)throw new ResponseStatusException(HttpStatus.CONFLICT,"This legacy upload has no assigned tenant storage scope; migrate its ownership before deletion.");
        long tenant=number(receipt,"tenant_id"),user=nullableNumber(receipt,"uploader_user_id");
        scope.require(tenant,user);
        storage.requireWritable(tenant);
        if("inprogress".equals(receipt.get("status")) || Set.of("PENDING","PROCESSING").contains(Objects.toString(receipt.get("processing_state"),"")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Wait for this upload to finish before deleting it.");
        var books=jdbc.queryForList("SELECT book_id,author_id FROM pdf_file_details WHERE tenant_id=? AND book_upload_id=? FOR UPDATE",tenant,upload);
        var sheets=jdbc.queryForList("SELECT file_id,original_upload_path,created_by,original_format FROM spreadsheet_file_details WHERE tenant_id=? AND upload_id=? FOR UPDATE",tenant,upload);
        if(books.size()+sheets.size()>1)throw new ResponseStatusException(HttpStatus.CONFLICT,"Upload ownership is ambiguous; deletion requires review.");
        Long book=books.isEmpty()?null:number(books.getFirst(),"book_id"), file=sheets.isEmpty()?null:number(sheets.getFirst(),"file_id");
        if(expectedKind!=null && !(expectedKind.equals("PDF")?Objects.equals(book,expectedId):Objects.equals(file,expectedId)))throw missing();
        if(!sheets.isEmpty())scope.require(tenant,nullableNumber(sheets.getFirst(),"created_by"));
        List<String> locators=new ArrayList<>();
        if(book!=null)locators.addAll(jdbc.queryForList("SELECT pdf_path FROM pdf_file_topic_details WHERE book_id=? AND pdf_path IS NOT NULL",String.class,book));
        if(file!=null){
            locators.add(Objects.toString(sheets.getFirst().get("original_upload_path"),""));
            locators.addAll(jdbc.queryForList("SELECT upload_path FROM spreadsheet_sheet_details WHERE file_id=?",String.class,file));
        }
        try {
            Set<Path> targets=new LinkedHashSet<>();
            for(String locator:locators)if(locator!=null&&!locator.isBlank())targets.add(ownedPath(tenant,locator));
            String filename=Objects.toString(receipt.get("file_name"),null);
            String format=book!=null?"PDF":sheets.isEmpty()?format(filename):Objects.toString(sheets.getFirst().get("original_format"),format(filename));
            Set<Path> folders=associatedFolders(tenant,user,filename,format,targets);
            // Reject shared legacy locators before touching storage, even when spelling differs.
            List<String> other=new ArrayList<>(jdbc.queryForList("SELECT t.pdf_path FROM pdf_file_topic_details t JOIN pdf_file_details b ON b.book_id=t.book_id WHERE b.tenant_id=? AND b.book_id<>? AND t.pdf_path IS NOT NULL",String.class,tenant,book==null?-1:book));
            other.addAll(jdbc.queryForList("SELECT original_upload_path FROM spreadsheet_file_details WHERE tenant_id=? AND file_id<>?",String.class,tenant,file==null?-1:file));
            other.addAll(jdbc.queryForList("SELECT s.upload_path FROM spreadsheet_sheet_details s JOIN spreadsheet_file_details f ON f.file_id=s.file_id WHERE f.tenant_id=? AND f.file_id<>?",String.class,tenant,file==null?-1:file));
            for(String locator:other)if(locator!=null&&!locator.isBlank()) {
                Path otherPath=normalize(tenant,locator);
                if(targets.contains(otherPath) || folders.stream().anyMatch(otherPath::startsWith))throw shared();
            }
            // A pending/failed receipt may own a directory before (or after) it has file locators.
            var otherReceipts=jdbc.queryForList("""
                    SELECT s.uploader_user_id,s.file_name,s.book_name,s.status,s.processing_state,
                           b.book_name AS saved_book_name,f.original_format
                    FROM pdf_file_status s LEFT JOIN pdf_file_details b ON b.book_upload_id=s.book_upload_id AND b.tenant_id=s.tenant_id
                    LEFT JOIN spreadsheet_file_details f ON f.upload_id=s.book_upload_id AND f.tenant_id=s.tenant_id
                    WHERE s.tenant_id=? AND s.book_upload_id<>? FOR UPDATE
                    """,tenant,upload);
            for(var otherReceipt:otherReceipts)if(!folders.isEmpty()) {
                long otherUser=nullableNumber(otherReceipt,"uploader_user_id");
                if((user<=0 || user==otherUser) && active(otherReceipt))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"Wait for the other upload using this uploader's storage to finish before deleting its matching folder.");
                for(Path claimed:claimedFolders(tenant,otherReceipt))if(folders.stream().anyMatch(folder->folder.startsWith(claimed) || claimed.startsWith(folder)))throw shared();
            }
            // Validate the entire selected subtree before any deletion. No link/junction is followed.
            for(Path folder:folders)visit(tenant,folder,false);
            for(Path folder:folders)visit(tenant,folder,true);
            for(Path target:targets) {
                ownedPath(tenant,target.toString());
                Files.deleteIfExists(target);
            }
            for(Path folder:folders)if(existingAttributes(folder)!=null)throw new IOException("The matching upload directory was not fully deleted.");
        } catch(IOException | SecurityException failure) {throw retryable();}
        if(book!=null){
            Object author=books.getFirst().get("author_id");
            jdbc.update("DELETE FROM pdf_file_topic_details WHERE book_id=?",book);
            jdbc.update("DELETE FROM pdf_file_details WHERE tenant_id=? AND book_id=?",tenant,book);
            // AuthorDetails retains the original aouthor_id primary-key spelling;
            // the book's foreign-key column is separately named author_id.
            if(author!=null)jdbc.update("DELETE FROM pdf_file_author_details WHERE aouthor_id=? AND NOT EXISTS(SELECT 1 FROM pdf_file_details WHERE author_id=?)",author,author);
        }
        if(file!=null){
            jdbc.update("DELETE FROM spreadsheet_sheet_rows WHERE file_id=?",file);
            jdbc.update("DELETE FROM spreadsheet_sheet_details WHERE file_id=?",file);
            jdbc.update("DELETE FROM spreadsheet_file_details WHERE tenant_id=? AND file_id=?",tenant,file);
        }
        if(jdbc.update("DELETE FROM pdf_file_status WHERE tenant_id=? AND book_upload_id=?",tenant,upload)!=1)throw missing();
    }
    private Set<Path> associatedFolders(long tenant,long user,String filename,String format,Set<Path> files)throws IOException {
        String stem=stem(filename);if(stem==null)return Set.of();
        Set<Path> candidates=new LinkedHashSet<>();
        if(user>0)for(String type:artifactFormats(format)) {
            Path directory=storage.documentDirectoryLocation(tenant,user,type,stem);
            // The writer sanitizes titles. A transformed spelling is never an exact filename match.
            if(directory.getFileName().toString().equals(stem))candidates.add(directory);
        }
        Path root=storage.tenantPath(tenant);
        for(Path file:files) {
            Path parent=file.getParent();
            if(parent!=null && parent.getFileName()!=null && parent.getFileName().toString().equals(stem))candidates.add(parent);
            // Legacy flat locators kept an adjacent filename-stem directory under the tenant root.
            if(root.equals(parent))candidates.add(parent.resolve(stem));
        }
        Set<Path> found=new LinkedHashSet<>();
        for(Path folder:candidates) {
            folder=folder.toAbsolutePath().normalize();
            if(protectedDirectory(tenant,folder))continue;
            BasicFileAttributes attributes=existingAttributes(folder);
            if(attributes==null)continue;
            storage.requirePath(tenant,folder);
            if(!attributes.isDirectory())throw new IOException("The matching upload directory is not a directory.");
            // Require the complete physical folder name, not a prefix or an aliased spelling.
            if(folder.toRealPath().getFileName().toString().equals(stem))found.add(folder);
        }
        var all=Set.copyOf(found);
        found.removeIf(child->all.stream().anyMatch(parent->!parent.equals(child) && child.startsWith(parent)));
        return found;
    }
    private Set<Path> claimedFolders(long tenant,Map<String,Object> receipt)throws IOException {
        long user=nullableNumber(receipt,"uploader_user_id");
        String filename=Objects.toString(receipt.get("file_name"),null);
        String saved=Objects.toString(receipt.get("book_name"),Objects.toString(receipt.get("saved_book_name"),null));
        String format=Objects.toString(receipt.get("original_format"),format(filename));
        if(!TenantStoragePaths.isDocumentType(format) && saved!=null)format="PDF";
        String name="PDF".equals(format) && saved!=null?saved:stem(filename);
        var folders=new LinkedHashSet<Path>();
        if(name!=null && user>0)for(String type:artifactFormats(format))folders.add(storage.documentDirectoryLocation(tenant,user,type,name));
        // Legacy flat uploads have no uploader segment; even a receipt without locators can own it.
        String stem=stem(filename);
        if(stem!=null)folders.add(storage.tenantPath(tenant).resolve(stem));
        return folders;
    }
    private boolean protectedDirectory(long tenant,Path folder)throws IOException {
        Path root=storage.tenantPath(tenant);
        if(!folder.startsWith(root) || folder.equals(root) || folder.equals(storage.base()))return true;
        Path relative=root.relativize(folder);
        return relative.getNameCount()<=2 && TenantStoragePaths.isDocumentType(relative.getName(0).toString());
    }
    private void visit(long tenant,Path folder,boolean delete)throws IOException {
        if(existingAttributes(folder)==null)return;
        if(protectedDirectory(tenant,folder))throw new IOException("Refusing to delete a storage parent directory.");
        storage.requirePath(tenant,folder);
        Files.walkFileTree(folder,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path directory,BasicFileAttributes attributes)throws IOException {
                storage.requirePath(tenant,directory);return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attributes)throws IOException {
                storage.requirePath(tenant,file);
                if(!attributes.isRegularFile() || attributes.isSymbolicLink())throw new IOException("Unsupported entry in the upload directory.");
                if(delete)Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file,IOException failure)throws IOException {
                if(failure instanceof NoSuchFileException)return FileVisitResult.CONTINUE;
                throw failure;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory,IOException failure)throws IOException {
                if(failure!=null && !(failure instanceof NoSuchFileException))throw failure;
                if(delete && existingAttributes(directory)!=null) {
                    storage.requirePath(tenant,directory);Files.deleteIfExists(directory);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
    private static BasicFileAttributes existingAttributes(Path path)throws IOException {
        try{return Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);}
        catch(NoSuchFileException missing){return null;}
    }
    private static Set<String> artifactFormats(String format) {
        if(!TenantStoragePaths.isDocumentType(format))return Set.of();
        String normalized=format.toUpperCase(Locale.ROOT);
        return normalized.equals("XLS")?Set.of("XLS","XLSX"):Set.of(normalized);
    }
    private static String format(String filename) {
        if(filename==null)return "";int dot=filename.lastIndexOf('.');
        return dot<0?"":filename.substring(dot+1).toUpperCase(Locale.ROOT);
    }
    private static String stem(String filename)throws IOException {
        if(filename==null || filename.isBlank())return null;
        if(filename.indexOf('/')>=0 || filename.indexOf('\\')>=0)throw new IOException("The saved upload filename is not a leaf name.");
        int dot=filename.lastIndexOf('.');String name=dot>=0?filename.substring(0,dot):filename;
        if(name.isBlank())return null;
        // Unsafe legacy names cannot identify a literal portable directory. Do not approximate them
        // with the writer's sanitizer: that could select a different upload's directory.
        try{return TenantStoragePaths.filename(name);}catch(IllegalArgumentException failure){return null;}
    }
    private static boolean active(Map<String,Object> receipt) {
        return "inprogress".equals(receipt.get("status")) || Set.of("PENDING","PROCESSING").contains(Objects.toString(receipt.get("processing_state"),""));
    }
    private static ResponseStatusException shared(){return new ResponseStatusException(HttpStatus.CONFLICT,"This upload shares a stored object or matching directory with another upload; deletion requires an ownership-reviewed migration.");}
    private Path ownedPath(long tenant,String locator)throws IOException {
        Path path=normalize(tenant,locator);
        if(!path.startsWith(storage.tenantPath(tenant)))throw new IOException("Stored path escapes tenant storage.");
        storage.requireDeletionPath(tenant,path);
        if(Files.exists(path,LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("Unsupported storage object.");
        return path;
    }
    private Path normalize(long tenant,String locator)throws IOException {
        try {
            Path path=Path.of(locator);
            for(Path part:path)if(part.toString().equals(".."))throw new IOException("Traversal is forbidden.");
            return (path.isAbsolute()?path:storage.tenantPath(tenant).resolve(path)).toAbsolutePath().normalize();
        } catch(InvalidPathException failure){throw new IOException("Invalid stored path.",failure);}
    }
    private static long number(Map<String,Object> row,String name){return ((Number)row.get(name)).longValue();}
    private static long nullableNumber(Map<String,Object> row,String name){return row.get(name) instanceof Number value?value.longValue():-1;}
    private static ResponseStatusException missing(){return new ResponseStatusException(HttpStatus.NOT_FOUND,"The upload was not found or is not owned by your account.");}
    private static ResponseStatusException invalid(){return new ResponseStatusException(HttpStatus.BAD_REQUEST,"A positive file or upload ID is required.");}
    private static ResponseStatusException retryable(){return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Deletion did not complete. Some stored artifacts may already have been removed; metadata is retained for cleanup. Retry Delete for the same file ID after the storage/database issue is corrected.");}
}
