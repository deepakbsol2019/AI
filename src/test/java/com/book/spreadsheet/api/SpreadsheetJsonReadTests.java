package com.book.spreadsheet.api;

import static org.assertj.core.api.Assertions.*;
import com.book.spreadsheet.persistence.*;
import com.book.spreadsheet.persistence.SpreadsheetRepository.*;
import com.book.storage.*;
import com.book.user.security.TenantContext;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Complete JSON is read from persisted rows, independently of preview pages and file bytes. */
class SpreadsheetJsonReadTests {
    @TempDir Path temporary;
    SpreadsheetRepository repository;
    SpreadsheetReadService service;
    final JsonMapper json=JsonMapper.builder().build();
    @BeforeEach void setup()throws Exception {
        var jdbc=SpreadsheetTestDatabase.create();
        repository=SpreadsheetTestDatabase.transactional(new SpreadsheetRepository(jdbc),jdbc);
        service=new SpreadsheetReadService(repository,new DocumentFileStore(new TenantStoragePaths(temporary.toString())));
    }
    @Test void fileJsonIncludesEveryOrderedSheetAndEveryStoredRowAcrossCursorBatches()throws Exception {
        var file=reserve("Workbook.xlsx","XLSX",3);
        var second=sheet(file,2,"Second",2);
        var first=sheet(file,1,"First",1201);
        var empty=sheet(file,3,"Empty",0);
        repository.complete(7,11,file,Map.of(first.sheetId(),1201L,second.sheetId(),2L,empty.sheetId(),0L));
        var output=new ByteArrayOutputStream();
        var callback=service.fileData(7,file);
        try(var ignored=TenantContext.use(8,22L,false)){callback.writeTo(output);}
        JsonNode result=json.readTree(output.toByteArray());
        assertThat(result.path("fileId").asLong()).isEqualTo(file);
        assertThat(result.path("fileName").asString()).isEqualTo("Workbook.xlsx");
        assertThat(result.path("sheetCount").asInt()).isEqualTo(3);
        assertThat(result.path("sheets").size()).isEqualTo(3);
        assertThat(result.at("/sheets/0/sheetId").asLong()).isEqualTo(first.sheetId());
        assertThat(result.at("/sheets/1/sheetId").asLong()).isEqualTo(second.sheetId());
        assertThat(result.at("/sheets/2/sheetId").asLong()).isEqualTo(empty.sheetId());
        assertThat(result.at("/sheets/0/rows").size()).isEqualTo(1201);
        assertThat(result.at("/sheets/0/rows/1200/rowNumber").asLong()).isEqualTo(2402);
        assertThat(result.at("/sheets/0/rows/0/payload/column_1").isString()).isTrue();
        assertThat(result.at("/sheets/0/rows/0/payload/column_1").asString()).isEqualTo("00000");
        assertThat(result.at("/sheets/0/rows/0/payload/column_2").asString()).isEqualTo("true");
        assertThat(result.at("/sheets/0/rows/1/payload/column_2").isNull()).isTrue();
        assertThat(result.at("/sheets/2/rows").isArray()).isTrue();
        assertThat(result.at("/sheets/2/rows").isEmpty()).isTrue();
        assertThat(output.toString(StandardCharsets.UTF_8)).doesNotContain("unused-original","unused-sheet","uploadPath","tenantId");
        assertThat(jsonForSheet(file,first.sheetId())).isEqualTo(result.at("/sheets/0"));
        assertThat(service.rows(7,file,first.sheetId(),4,100).rows()).hasSize(100);
    }
    @Test void csvFileDataUsesTheSameStoredSheetContractWithoutPreviewLimits()throws Exception {
        long file=reserve("Rows.csv","CSV",1);
        var sheet=sheet(file,1,"Sheet1",501);
        repository.complete(7,11,file,Map.of(sheet.sheetId(),501L));
        var output=new ByteArrayOutputStream();service.fileData(7,file).writeTo(output);
        JsonNode result=json.readTree(output.toByteArray());
        assertThat(result.path("sheets").size()).isEqualTo(1);
        assertThat(result.at("/sheets/0/rows").size()).isEqualTo(501);
        assertThat(jsonForSheet(file,sheet.sheetId())).isEqualTo(result.at("/sheets/0"));
    }
    @Test void sheetDataContainsOnlyTheSelectedSheetAndKeepsTheExistingJsonStructure()throws Exception {
        long file=reserve("Specific.xls","XLS",2);
        var one=sheet(file,1,"One",1);var two=sheet(file,2,"Two",501);
        repository.complete(7,11,file,Map.of(one.sheetId(),1L,two.sheetId(),501L));
        var result=jsonForSheet(file,two.sheetId());
        assertThat(result.path("sheetName").asString()).isEqualTo("Two");
        assertThat(result.has("sheets")).isFalse();
        assertThat(result.path("rows").size()).isEqualTo(501);
        assertThat(result.at("/rows/0/rowNumber").isIntegralNumber()).isTrue();
        assertThat(result.at("/rows/0/payload/column_1").asString()).isEqualTo("00000");
    }
    @Test void wrongTenantMismatchedSheetAndIncompleteFileAreRejectedBeforeStreaming()throws Exception {
        long file=reserve("Visible.csv","CSV",1);var visible=sheet(file,1,"Visible",0);
        repository.complete(7,11,file,Map.of(visible.sheetId(),0L));
        long pending=reserve("Pending.csv","CSV",1);var other=sheet(pending,1,"Other",0);
        assertThatThrownBy(()->service.fileData(8,file)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(404));
        assertThatThrownBy(()->service.data(8,file,visible.sheetId())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->service.data(7,file,other.sheetId())).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(404));
        assertThatThrownBy(()->service.fileData(7,pending)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->service.data(7,pending,other.sheetId())).isInstanceOf(ResponseStatusException.class);
    }
    private long reserve(String name,String format,int sheets){
        long file=repository.reserve(7,11,name,name,format).file().fileId();
        repository.original(7,11,file,"unused-original",sheets);return file;
    }
    private SheetRecord sheet(long file,int index,String name,int count){
        var header=new LinkedHashMap<String,String>();header.put("column_1","ID");header.put("column_2","Value");
        var sheet=repository.createSheet(7,11,file,index,name,2,header);
        repository.sheetArtifact(7,11,file,sheet.sheetId(),"unused-sheet");
        for(int offset=0;offset<count;offset+=500){
            var rows=new ArrayList<Map<String,String>>();var numbers=new ArrayList<Long>();
            for(int i=offset;i<Math.min(offset+500,count);i++){
                var row=new LinkedHashMap<String,String>();row.put("column_1",String.format(Locale.ROOT,"%05d",i));row.put("column_2",i%2==0?"true":null);
                rows.add(row);numbers.add(2L+i*2);
            }
            repository.insertRows(7,11,file,sheet.sheetId(),rows,numbers);
        }
        return sheet;
    }
    private JsonNode jsonForSheet(long file,long sheet)throws Exception {
        var output=new ByteArrayOutputStream();service.data(7,file,sheet).writeTo(output);return json.readTree(output.toByteArray());
    }
}
