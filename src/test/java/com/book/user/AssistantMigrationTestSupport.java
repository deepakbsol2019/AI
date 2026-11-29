package com.book.user;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Runs the production DDL/seeds with only MySQL trigger/dialect syntax adapted for H2. */
public final class AssistantMigrationTestSupport {
    private AssistantMigrationTestSupport() { }
    public static void applyCurrent(JdbcTemplate jdbc) {
        apply(jdbc,"20261129_global_assistant.sql");
        apply(jdbc,"20261129_retire_legacy_assistant.sql");
    }
    public static void apply(JdbcTemplate jdbc,String name) {
        try {
            String sql=new ClassPathResource("db/manual/"+name).getContentAsString(StandardCharsets.UTF_8)
                    .replaceAll("(?m)^SET time_zone[^;]*;","")
                    .replaceAll("(?s)DELIMITER \\$\\$.*?DELIMITER ;","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci","")
                    .replace("UTC_TIMESTAMP(6)","CURRENT_TIMESTAMP")
                    .replace(" INT UNSIGNED"," INT")
                    .replaceAll("'(\\{[^']*})'","'$1' FORMAT JSON");
            new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
        } catch(IOException failure) { throw new IllegalStateException("Could not load assistant migration fixture.",failure); }
    }
}
