package com.book.user;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Production 18-table DDL/catalog, with only MySQL storage syntax adapted to H2. */
public final class AuthTestDatabase {
    public static com.book.storage.TenantStoragePaths storage() {
        try { return new com.book.storage.TenantStoragePaths(java.nio.file.Files.createTempDirectory("tenant-storage-test-").toString()); }
        catch(IOException failure) { throw new IllegalStateException(failure); }
    }
    private AuthTestDatabase() { }
    /** Historical migrations retain their original names; fixtures exercise the final migrated schema. */
    public static String documentTableNames(String sql) {
        return sql.replaceAll("\\bbook_details\\b", "pdf_file_details")
                .replaceAll("\\bauthor_details\\b", "pdf_file_author_details")
                .replaceAll("\\btopic_details\\b", "pdf_file_topic_details")
                .replaceAll("\\bbook_upload_status\\b", "pdf_file_status")
                .replaceAll("\\bupload_file_excel_sheet_csv\\b", "spreadsheet_file_details")
                .replaceAll("\\bupload_sheet_csv_xlsx\\b", "spreadsheet_sheet_details")
                .replaceAll("\\bupload_sheet_rows_csv_xlsx\\b", "spreadsheet_sheet_rows");
    }
    public static JdbcTemplate create() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:auth_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        initialize(jdbc);
        return jdbc;
    }
    public static void initialize(JdbcTemplate jdbc) {
        initializeLegacy(jdbc);
        AssistantMigrationTestSupport.applyCurrent(jdbc);
        initializeSpreadsheetJson(jdbc);
    }
    private static void initializeSpreadsheetJson(JdbcTemplate jdbc) {
        try {
            String jsonEndpoints=new ClassPathResource("db/manual/20261129_spreadsheet_json_endpoints.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "").replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(jsonEndpoints.getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
        } catch(IOException error) { throw new IllegalStateException("The spreadsheet JSON endpoints could not be loaded.",error); }
    }
    /** Representative installed schema before the replacement's forward migration. */
    public static JdbcTemplate createLegacy() {
        JdbcDataSource source=new JdbcDataSource();
        source.setURL("jdbc:h2:mem:legacy_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        JdbcTemplate jdbc=new JdbcTemplate(source);initializeLegacy(jdbc);return jdbc;
    }
    private static void initializeLegacy(JdbcTemplate jdbc) {
        try {
            String sql = new ClassPathResource("db/manual/20261125_user_auth.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "")
                    .replaceAll("(?s)-- Existing catalog rows.*?DELIMITER ;", "")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci", "")
                    .replace(" COLLATE utf8mb4_0900_bin", "")
                    .replace(") STORED", ")")
                    .replace("UTC_TIMESTAMP(6)", "CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(sql).getBytes(StandardCharsets.UTF_8)))
                    .execute(java.util.Objects.requireNonNull(jdbc.getDataSource()));
            String superUser = new ClassPathResource("db/manual/20261125_super_user_permissions.sql")
                    .getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "")
                    .replace("UTC_TIMESTAMP(6)", "CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(superUser).getBytes(StandardCharsets.UTF_8)))
                    .execute(java.util.Objects.requireNonNull(jdbc.getDataSource()));
            String roles=new ClassPathResource("db/manual/20261125_role_management.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "")
                    .replaceAll("(?s)DELIMITER \\$\\$.*?DELIMITER ;", "ALTER TABLE permissions ADD COLUMN IF NOT EXISTS is_delegable BOOLEAN NOT NULL DEFAULT FALSE; UPDATE permissions SET is_delegable=TRUE WHERE permission_code IN ('BOOKS.VIEW','BOOKS.UPLOAD','BOOKS.DOWNLOAD','BOOKS.EDIT','BOOKS.DELETE','ACCOUNT.VIEW');")
                    .replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(roles).getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            String management=new ClassPathResource("db/manual/20261126_user_management.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "")
                    .replaceAll("(?s)DELIMITER \\$\\$.*?DELIMITER ;", "ALTER TABLE users ADD COLUMN IF NOT EXISTS management_version BIGINT NOT NULL DEFAULT 1;")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci", "").replace(") STORED",")").replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(management).getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            String creation=new ClassPathResource("db/manual/20261126_user_creation_soft_delete.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "")
                    .replaceAll("(?s)DELIMITER \\$\\$.*?DELIMITER ;", "ALTER TABLE users ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMP(6) NULL;")
                    .replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(creation).getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            String profile=new ClassPathResource("db/manual/20261126_profile_permissions_add_user.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "").replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(profile).getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            String history=new ClassPathResource("db/manual/20261126_upload_history.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "")
                    .replaceAll("(?s)DELIMITER \\$\\$.*?DELIMITER ;", "")
                    .replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(history).getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            String spreadsheets=new ClassPathResource("db/manual/20261126_spreadsheet_endpoints.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "").replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(documentTableNames(spreadsheets).getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            String deletes=new ClassPathResource("db/manual/20261128_file_delete_endpoints.sql").getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;", "").replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
            new ResourceDatabasePopulator(new ByteArrayResource(deletes.getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            for(String migration:java.util.List.of("20261128_file_delete_capabilities.sql","20261128_persistent_chats.sql","20261128_super_user_file_ai_permissions.sql","20261128_ai_support_integration.sql","20261128_ai_support_recovery.sql")) {
                String extension=new ClassPathResource("db/manual/"+migration).getContentAsString(StandardCharsets.UTF_8)
                        .replaceAll("(?m)^SET time_zone[^;]*;", "")
                        .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci", "")
                        .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci", "")
                        .replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP");
                new ResourceDatabasePopulator(new ByteArrayResource(extension.getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
            }
        } catch (IOException error) { throw new IllegalStateException("The authentication schema could not be loaded.", error); }
    }
}
