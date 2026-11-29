package com.book.upload;

import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import com.book.spreadsheet.persistence.SpreadsheetTestDatabase;
import com.book.spreadsheet.persistence.SpreadsheetRepository;
import com.book.storage.TenantStoragePaths;
import com.book.tools.ServiceToolAccess;
import com.book.upload.service.UploadedFileDeletionService;
import com.book.upload.service.FileDeletionPolicy;
import com.book.user.security.TenantContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UploadedFileDeletionTests {
    @TempDir Path root;
    JdbcTemplate jdbc;
    TenantStoragePaths storage;
    ServiceToolAccess access;
    FileDeletionPolicy policy;
    UploadedFileDeletionService service;
    @BeforeEach void setup()throws Exception {
        jdbc=SpreadsheetTestDatabase.create();
        jdbc.execute("ALTER TABLE pdf_file_details ADD COLUMN book_upload_id BIGINT");
        jdbc.execute("ALTER TABLE pdf_file_details ADD COLUMN author_id BIGINT");
        // Column names and parent/child references follow the current entity mappings.
        jdbc.execute("CREATE TABLE pdf_file_author_details(aouthor_id BIGINT PRIMARY KEY)");
        jdbc.execute("ALTER TABLE pdf_file_details ADD CONSTRAINT fk_delete_author FOREIGN KEY(author_id) REFERENCES pdf_file_author_details(aouthor_id)");
        jdbc.execute("ALTER TABLE pdf_file_details ADD CONSTRAINT fk_delete_upload FOREIGN KEY(book_upload_id) REFERENCES pdf_file_status(book_upload_id)");
        jdbc.execute("CREATE TABLE pdf_file_topic_details(topic_id BIGINT PRIMARY KEY,book_id BIGINT NOT NULL,pdf_path VARCHAR(2048),FOREIGN KEY(book_id) REFERENCES pdf_file_details(book_id))");
        storage=new TenantStoragePaths(root.toString());storage.provision(1);storage.provision(2);
        access=mock(ServiceToolAccess.class);
        policy=mock(FileDeletionPolicy.class);
        when(policy.scope(any())).thenAnswer(call->new FileDeletionPolicy.Scope(TenantContext.requireTenantId(),TenantContext.requireUserId(),false,false,true));
        service=new UploadedFileDeletionService(jdbc,storage,new DataSourceTransactionManager(jdbc.getDataSource()),access,policy);
    }
    Path pdf(long id,long tenant,long user)throws Exception {
        Path file=Files.writeString(storage.tenantPath(tenant).resolve("file-"+id+".pdf"),"pdf "+id);
        receipt(id,tenant,user,"Success","COMPLETED");
        jdbc.update("INSERT INTO pdf_file_author_details(aouthor_id) VALUES(?)",id);
        jdbc.update("UPDATE pdf_file_status SET file_name='identical.pdf' WHERE book_upload_id=?",id);
        jdbc.update("INSERT INTO pdf_file_details(book_id,tenant_id,book_name,book_upload_id,author_id) VALUES(?,?,?,?,?)",id,tenant,"Book "+id,id,id);
        jdbc.update("INSERT INTO pdf_file_topic_details VALUES(?,?,?)",id,id,file.toString());
        return file;
    }
    void receipt(long id,long tenant,long user,String status,String state){jdbc.update("INSERT INTO pdf_file_status(book_upload_id,tenant_id,uploader_user_id,status,processing_state,message) VALUES(?,?,?,?,?,'test')",id,tenant,user,status,state);}
    long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    Path folderPdf(long id,String filename,String folderName)throws Exception {
        Path original=pdf(id,1,11);
        Path folder=storage.documentDirectory(1,11,"PDF",folderName);
        Path artifact=Files.move(original,folder.resolve("chapter-"+id+".pdf"));
        jdbc.update("UPDATE pdf_file_status SET file_name=?,book_name=? WHERE book_upload_id=?",filename,folderName,id);
        jdbc.update("UPDATE pdf_file_topic_details SET pdf_path=? WHERE topic_id=?",artifact.toString(),id);
        return artifact;
    }

    @Test void deletesOnlySelectedPdfIdWithIdenticalNames()throws Exception {
        Path first=pdf(1,1,11), second=pdf(2,1,11), foreign=pdf(3,2,22);
        try(var ignored=TenantContext.use(1,11L,false)){service.deletePdf(1);}
        assertThat(first).doesNotExist();assertThat(second).exists();assertThat(foreign).exists();
        assertThat(count("pdf_file_details")).isEqualTo(2);
        assertThat(count("pdf_file_topic_details")).isEqualTo(2);
        assertThat(count("pdf_file_author_details")).isEqualTo(2);
        assertThat(count("pdf_file_status")).isEqualTo(2);
        verify(access).require("DELETE","/api/books/1");
    }
    @Test void storageIsNotRolledBackButDatabaseFailureRetainsRetryLocators()throws Exception {
        Path first=pdf(1,1,11);
        jdbc.execute("CREATE TABLE deletion_blocker(upload_id BIGINT,FOREIGN KEY(upload_id) REFERENCES pdf_file_status(book_upload_id))");
        jdbc.update("INSERT INTO deletion_blocker VALUES(1)");
        try(var ignored=TenantContext.use(1,11L,false)){
            assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(503));
            assertThat(first).doesNotExist();
            assertThat(count("pdf_file_details")).isEqualTo(1);
            assertThat(count("pdf_file_topic_details")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT pdf_path FROM pdf_file_topic_details WHERE topic_id=1",String.class)).isEqualTo(first.toString());
            jdbc.update("DELETE FROM deletion_blocker");
            service.deletePdf(1);
            assertThat(count("pdf_file_details")).isZero();assertThat(count("pdf_file_status")).isZero();
        }
    }
    @Test void rejectsNonOwnerForeignTenantAndActiveUploadsWithoutStorageChanges()throws Exception {
        Path first=pdf(1,1,11), foreign=pdf(2,2,11);
        try(var ignored=TenantContext.use(1,22L,false)){assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(404));}
        try(var ignored=TenantContext.use(1,11L,false)){
            assertThatThrownBy(()->service.deletePdf(2)).isInstanceOf(ResponseStatusException.class);
            jdbc.update("UPDATE pdf_file_status SET status='inprogress',processing_state='PROCESSING' WHERE book_upload_id=1");
            assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
        }
        assertThat(first).exists();assertThat(foreign).exists();assertThat(count("pdf_file_details")).isEqualTo(2);
    }
    @Test void refusesSharedStorageKeysEvenForDifferentIds()throws Exception {
        Path first=pdf(1,1,11);pdf(2,1,11);
        jdbc.update("UPDATE pdf_file_topic_details SET pdf_path=? WHERE topic_id=2",first.toString());
        try(var ignored=TenantContext.use(1,11L,false)){
            assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
        }
        assertThat(first).exists();assertThat(count("pdf_file_details")).isEqualTo(2);
    }
    @Test void storageFailureKeepsMetadataAndCanBeRetried()throws Exception {
        Path first=pdf(1,1,11);
        var failing=spy(storage);
        doThrow(new IOException("offline")).when(failing).requirePath(eq(1L),any(Path.class));
        var retryService=new UploadedFileDeletionService(jdbc,failing,new DataSourceTransactionManager(jdbc.getDataSource()),access,policy);
        try(var ignored=TenantContext.use(1,11L,false)){
            assertThatThrownBy(()->retryService.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(503));
            assertThat(first).exists();assertThat(count("pdf_file_details")).isEqualTo(1);
            service.deletePdf(1);assertThat(first).doesNotExist();
        }
    }
    @Test void deletesSpreadsheetOriginalSheetArtifactsAndRowsWithoutTouchingAnotherFile()throws Exception {
        var repository=SpreadsheetTestDatabase.transactional(new SpreadsheetRepository(jdbc),jdbc);
        var one=repository.reserve(1,11,"same.csv","first","CSV");
        var two=repository.reserve(1,11,"same.csv","second","CSV");
        Path original=Files.writeString(storage.tenantPath(1).resolve("original.csv"),"a\n1"), extracted=Files.writeString(storage.tenantPath(1).resolve("sheet.csv"),"a\n1"), other=Files.writeString(storage.tenantPath(1).resolve("other.csv"),"a\n2");
        repository.original(1,11,one.file().fileId(),original.toString(),1);
        var sheet=repository.createSheet(1,11,one.file().fileId(),1,"Sheet",1,Map.of("column_1","a"));
        repository.sheetArtifact(1,11,one.file().fileId(),sheet.sheetId(),extracted.toString());
        repository.insertRows(1,11,one.file().fileId(),sheet.sheetId(),java.util.List.of(Map.of("column_1","1")),java.util.List.of(2L));
        repository.complete(1,11,one.file().fileId(),Map.of(sheet.sheetId(),1L));
        repository.original(1,11,two.file().fileId(),other.toString(),1);
        try(var ignored=TenantContext.use(1,11L,false)){service.deleteSpreadsheet(one.file().fileId());}
        assertThat(original).doesNotExist();assertThat(extracted).doesNotExist();assertThat(other).exists();
        assertThat(count("spreadsheet_file_details")).isEqualTo(1);assertThat(count("spreadsheet_sheet_details")).isZero();assertThat(count("spreadsheet_sheet_rows")).isZero();assertThat(count("pdf_file_status")).isEqualTo(1);
    }
    @Test void deletesFailedReceiptAndEnforcesToolBoundary() {
        receipt(1,1,11,"failed","FAILED");
        try(var ignored=TenantContext.use(1,11L,false)){service.deleteUpload(1);}
        assertThat(count("pdf_file_status")).isZero();
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN)).when(access).require(anyString(),anyString());
        try(var ignored=TenantContext.use(1,11L,false)){assertThatThrownBy(()->service.deletePdf(1)).isInstanceOf(ResponseStatusException.class);}
        assertThatThrownBy(()->service.deleteSpreadsheet(1)).isInstanceOf(ResponseStatusException.class);
    }
    @Test void tenantAdminCanDeleteAnotherUploaderButOnlyGlobalSuperUserCrossesTenants()throws Exception {
        Path local=pdf(1,1,22), foreign=pdf(2,2,22);
        doReturn(new FileDeletionPolicy.Scope(1,11,false,true,true)).when(policy).scope(any());
        try(var ignored=TenantContext.use(1,11L,false)) {
            service.deletePdf(1);assertThat(local).doesNotExist();
            assertThatThrownBy(()->service.deletePdf(2)).isInstanceOf(ResponseStatusException.class);
            assertThat(foreign).exists();
            when(policy.scope(any())).thenReturn(new FileDeletionPolicy.Scope(1,11,true,false,true));
            service.deletePdf(2);assertThat(foreign).doesNotExist();
        }
        assertThat(count("pdf_file_details")).isZero();assertThat(count("pdf_file_status")).isZero();
    }
    @Test void recursivelyDeletesExactPdfFolderAndKeepsPrefixesUploaderAndTenantParents()throws Exception {
        Path artifact=folderPdf(1,"book.pdf","book"), folder=artifact.getParent();
        Path nested=Files.createDirectories(folder.resolve("nested").resolve("pages"));
        Files.writeString(nested.resolve("unlisted.txt"),"associated output");
        Path plural=storage.documentDirectory(1,11,"PDF","books"), backup=storage.documentDirectory(1,11,"PDF","book_backup");
        Path otherUser=storage.documentDirectory(1,22,"PDF","book"), otherTenant=storage.documentDirectory(2,22,"PDF","book");
        for(Path other:List.of(plural,backup,otherUser,otherTenant))Files.writeString(other.resolve("keep.txt"),"keep");
        try(var ignored=TenantContext.use(1,11L,false)){service.deletePdf(1);}
        assertThat(folder).doesNotExist();
        for(Path other:List.of(plural,backup,otherUser,otherTenant))assertThat(other.resolve("keep.txt")).exists();
        assertThat(folder.getParent()).isDirectory();assertThat(storage.tenantPath(1)).isDirectory();assertThat(root).isDirectory();
        assertThat(count("pdf_file_status")).isZero();
    }
    @Test void commonSpreadsheetCleanupUsesFinalExtensionAndIncludesXlsConvertedSheetDirectory()throws Exception {
        var repository=SpreadsheetTestDatabase.transactional(new SpreadsheetRepository(jdbc),jdbc);
        for(String format:List.of("CSV","XLSX","XLS")) {
            String name=format.equals("CSV")?"sales.report":"quarter.report."+format;
            var upload=repository.reserve(1,11,name+"."+format.toLowerCase(),name,format);
            Path folder=storage.documentDirectory(1,11,format,name);
            Path sheetFolder=storage.documentDirectory(1,11,format.equals("XLS")?"XLSX":format,name);
            Path original=Files.writeString(folder.resolve("original."+format.toLowerCase()),"source");
            Path extracted=Files.writeString(sheetFolder.resolve("sheet.xlsx"),"sheet");
            Files.writeString(Files.createDirectories(sheetFolder.resolve("nested")).resolve("unlisted.txt"),"output");
            Path prefix=storage.documentDirectory(1,11,format,name.substring(0,name.indexOf('.')));
            Files.writeString(prefix.resolve("keep.txt"),"unrelated");
            repository.original(1,11,upload.file().fileId(),original.toString(),1);
            var sheet=repository.createSheet(1,11,upload.file().fileId(),1,"Sheet",1,Map.of("column_1","a"));
            repository.sheetArtifact(1,11,upload.file().fileId(),sheet.sheetId(),extracted.toString());
            repository.complete(1,11,upload.file().fileId(),Map.of(sheet.sheetId(),0L));
            try(var ignored=TenantContext.use(1,11L,false)){service.deleteSpreadsheet(upload.file().fileId());}
            assertThat(folder).doesNotExist();assertThat(sheetFolder).doesNotExist();assertThat(prefix.resolve("keep.txt")).exists();
            assertThat(folder.getParent()).isDirectory();assertThat(sheetFolder.getParent()).isDirectory();
        }
        assertThat(count("spreadsheet_file_details")).isZero();assertThat(count("pdf_file_status")).isZero();
    }
    @Test void refusesFolderContainingAnotherUploadsDifferentArtifact()throws Exception {
        Path artifact=folderPdf(1,"book.pdf","book"), other=pdf(2,1,22);
        Path shared=Files.move(other,artifact.getParent().resolve("another-upload.pdf"));
        jdbc.update("UPDATE pdf_file_topic_details SET pdf_path=? WHERE topic_id=2",shared.toString());
        try(var ignored=TenantContext.use(1,11L,false)) {
            assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
        }
        assertThat(artifact).exists();assertThat(shared).exists();assertThat(count("pdf_file_status")).isEqualTo(2);
    }
    @Test void protectsMatchingDirectoryClaimedByFailedReceiptWithoutFileLocators()throws Exception {
        Path artifact=folderPdf(1,"book.pdf","book");
        receipt(2,1,11,"failed","FAILED");
        jdbc.update("UPDATE pdf_file_status SET file_name='different.pdf',book_name='book' WHERE book_upload_id=2");
        try(var ignored=TenantContext.use(1,11L,false)) {
            assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
        }
        assertThat(artifact).exists();assertThat(count("pdf_file_status")).isEqualTo(2);
    }
    @Test void deletesLegacyAdjacentExactFolderButProtectsReceiptOnlySharedLegacyFolder()throws Exception {
        Path artifact=pdf(1,1,11);
        jdbc.update("UPDATE pdf_file_status SET file_name='book.pdf' WHERE book_upload_id=1");
        Path folder=Files.createDirectory(storage.tenantPath(1).resolve("book"));
        Files.writeString(folder.resolve("output.txt"),"output");
        receipt(2,1,22,"failed","FAILED");
        jdbc.update("UPDATE pdf_file_status SET file_name='book.csv' WHERE book_upload_id=2");
        try(var ignored=TenantContext.use(1,11L,false)) {
            assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
            assertThat(artifact).exists();assertThat(folder).isDirectory();
            jdbc.update("DELETE FROM pdf_file_status WHERE book_upload_id=2");
            service.deletePdf(1);
        }
        assertThat(artifact).doesNotExist();assertThat(folder).doesNotExist();assertThat(storage.tenantPath(1)).isDirectory();
    }
    @Test void removesFailedReceiptFolderEvenWithoutPublishedFileMetadata()throws Exception {
        receipt(1,1,11,"failed","FAILED");
        jdbc.update("UPDATE pdf_file_status SET file_name='failed.report.csv' WHERE book_upload_id=1");
        Path folder=storage.documentDirectory(1,11,"CSV","failed.report");
        Files.writeString(folder.resolve("partial.csv"),"partial");
        try(var ignored=TenantContext.use(1,11L,false)){service.deleteUpload(1);}
        assertThat(folder).doesNotExist();assertThat(count("pdf_file_status")).isZero();
    }
    @Test void missingArtifactFolderAndTenantRootAreGracefulOnMetadataRetry()throws Exception {
        Path artifact=folderPdf(1,"book.pdf","book");
        Files.delete(artifact);Files.delete(artifact.getParent());
        Files.delete(artifact.getParent().getParent());Files.delete(artifact.getParent().getParent().getParent());
        Files.delete(storage.tenantPath(1));
        try(var ignored=TenantContext.use(1,11L,false)){service.deletePdf(1);}
        assertThat(count("pdf_file_details")).isZero();assertThat(count("pdf_file_status")).isZero();
        assertThat(storage.tenantPath(1)).doesNotExist();assertThat(storage.tenantPath(2)).isDirectory();
    }
    @Test void refusesSymlinkSubtreeBeforeDeletingAnyFiles()throws Exception {
        Path artifact=folderPdf(1,"book.pdf","book");
        Path outside=Files.writeString(root.resolve("outside.txt"),"keep");
        Path link=artifact.getParent().resolve("escape.txt");
        try {Files.createSymbolicLink(link,outside);}
        catch(IOException|UnsupportedOperationException|SecurityException unavailable) {Assumptions.abort("Symlink creation is unavailable on this filesystem: "+unavailable.getMessage());}
        try(var ignored=TenantContext.use(1,11L,false)) {
            assertThatThrownBy(()->service.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(503));
        }
        assertThat(artifact).exists();assertThat(outside).hasContent("keep");assertThat(count("pdf_file_details")).isEqualTo(1);
    }
    @Test void partialRecursiveFailureRetainsManifestAndRetryRemovesRemainder()throws Exception {
        Path artifact=folderPdf(1,"book.pdf","book"), extra=Files.writeString(artifact.getParent().resolve("extra.txt"),"extra");
        var failing=spy(storage);
        doAnswer(call->{
            Path path=call.getArgument(1);
            if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && (!Files.exists(artifact) || !Files.exists(extra)))
                throw new IOException("Storage became unavailable after the first deletion.");
            return call.callRealMethod();
        }).when(failing).requirePath(eq(1L),any(Path.class));
        var retryService=new UploadedFileDeletionService(jdbc,failing,new DataSourceTransactionManager(jdbc.getDataSource()),access,policy);
        try(var ignored=TenantContext.use(1,11L,false)) {
            assertThatThrownBy(()->retryService.deletePdf(1)).isInstanceOfSatisfying(ResponseStatusException.class,e->{
                assertThat(e.getStatusCode().value()).isEqualTo(503);assertThat(e.getReason()).contains("Some stored artifacts may already have been removed","metadata is retained");
            });
            assertThat(Files.exists(artifact)^Files.exists(extra)).isTrue();
            assertThat(count("pdf_file_details")).isEqualTo(1);assertThat(count("pdf_file_topic_details")).isEqualTo(1);assertThat(count("pdf_file_status")).isEqualTo(1);
            service.deletePdf(1);
        }
        assertThat(artifact.getParent()).doesNotExist();assertThat(count("pdf_file_status")).isZero();
    }
    @Test void doesNotUseSanitizedOrCaseAliasedNamesAsExactFolderMatches()throws Exception {
        Path unsafe=folderPdf(1,"unsafe:name.pdf","unsafe_name");
        Path unsafeExtra=Files.writeString(unsafe.getParent().resolve("keep.txt"),"keep");
        Path cased=folderPdf(2,"casebook.pdf","CaseBook");
        Path caseExtra=Files.writeString(cased.getParent().resolve("keep.txt"),"keep");
        try(var ignored=TenantContext.use(1,11L,false)){service.deletePdf(1);service.deletePdf(2);}
        assertThat(unsafe).doesNotExist();assertThat(cased).doesNotExist();
        assertThat(unsafeExtra).exists();assertThat(caseExtra).exists();
    }
    @Test void uploaderContainerWhoseNameMatchesStemIsNeverRecursivelyDeleted()throws Exception {
        Path file=pdf(1,1,11);
        Path userFolder=storage.documentDirectory(1,11,"PDF","temporary").getParent();
        Path artifact=Files.move(file,userFolder.resolve("chapter.pdf")), other=Files.writeString(userFolder.resolve("keep.pdf"),"keep");
        jdbc.update("UPDATE pdf_file_status SET file_name='11.pdf' WHERE book_upload_id=1");
        jdbc.update("UPDATE pdf_file_topic_details SET pdf_path=? WHERE topic_id=1",artifact.toString());
        try(var ignored=TenantContext.use(1,11L,false)){service.deletePdf(1);}
        assertThat(artifact).doesNotExist();assertThat(other).exists();assertThat(userFolder).isDirectory();
    }
    @Test void newSpreadsheetReceiptWaitsUntilSameUploaderFolderDeletionFinishes()throws Exception {
        Path artifact=folderPdf(1,"book.pdf","book");
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var paused=new AtomicBoolean();
        var blocking=spy(storage);
        doAnswer(call->{
            Path path=call.getArgument(1);
            if(path.equals(artifact.getParent()) && paused.compareAndSet(false,true)) {
                entered.countDown();
                if(!release.await(5,TimeUnit.SECONDS))throw new IOException("Test did not release deletion.");
            }
            return call.callRealMethod();
        }).when(blocking).requirePath(eq(1L),any(Path.class));
        var deleting=new UploadedFileDeletionService(jdbc,blocking,new DataSourceTransactionManager(jdbc.getDataSource()),access,policy);
        var repository=SpreadsheetTestDatabase.transactional(new SpreadsheetRepository(jdbc),jdbc);
        var tasks=Executors.newFixedThreadPool(2);
        try {
            Future<?> deletion=tasks.submit(()->{try(var ignored=TenantContext.use(1,11L,false)){deleting.deletePdf(1);}});
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var reserving=new CountDownLatch(1);
            Future<SpreadsheetRepository.Reservation> reservation=tasks.submit(()->{
                reserving.countDown();return repository.reserve(1,11,"after-delete.csv","after-delete","CSV");
            });
            assertThat(reserving.await(5,TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(()->reservation.get(150,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThat(artifact).exists();
            release.countDown();deletion.get(5,TimeUnit.SECONDS);
            assertThat(reservation.get(5,TimeUnit.SECONDS).file().fileName()).isEqualTo("after-delete.csv");
            assertThat(artifact.getParent()).doesNotExist();assertThat(count("pdf_file_status")).isEqualTo(1);
        } finally {release.countDown();tasks.shutdownNow();}
    }
}
