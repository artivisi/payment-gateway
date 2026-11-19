package com.artivisi.paymentgateway.config.migration;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.config.AdapterSettingsConverter;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V14 against a database that already has escrows, as production does: every existing row must end
 * with an encrypted empty settings document and the column NOT NULL. The suite's own database is
 * migrated from empty, so it never exercises the backfill.
 */
class V14BackfillIntegrationTest extends AbstractIntegrationTest {

    private static final String SCHEMA = "v14_backfill_check";

    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;
    @Autowired V14__escrow_adapter_settings v14;

    @Test
    void existingEscrowsGetAnEncryptedEmptyDocument() {
        jdbc.execute("drop schema if exists " + SCHEMA + " cascade");
        Flyway.configure().dataSource(dataSource).schemas(SCHEMA).locations("classpath:db/migration")
                .target("13").load().migrate();

        // Fill every NOT NULL column of escrow_account at V13 with a placeholder of its type.
        List<Map<String, Object>> columns = jdbc.queryForList("""
                select column_name, data_type from information_schema.columns
                where table_schema = ? and table_name = 'escrow_account' and is_nullable = 'NO'
                  and column_default is null
                """, SCHEMA);
        StringBuilder names = new StringBuilder();
        StringBuilder values = new StringBuilder();
        for (Map<String, Object> c : columns) {
            names.append(names.isEmpty() ? "" : ", ").append(c.get("column_name"));
            String type = (String) c.get("data_type");
            String value = switch (type) {
                case "boolean" -> "true";
                case "integer", "bigint", "numeric", "smallint" -> "1";
                case "timestamp with time zone", "timestamp without time zone" -> "now()";
                default -> "'x" + c.get("column_name") + "'";
            };
            values.append(values.isEmpty() ? "" : ", ").append(value);
        }
        jdbc.execute("insert into " + SCHEMA + ".escrow_account (" + names + ") values (" + values + ")");

        Flyway.configure().dataSource(dataSource).schemas(SCHEMA).locations("classpath:db/migration")
                .javaMigrations(v14).load().migrate();

        String stored = jdbc.queryForObject("select adapter_settings from " + SCHEMA + ".escrow_account", String.class);
        assertThat(new AdapterSettingsConverter().convertToEntityAttribute(stored)).isEmpty();
        assertThat(jdbc.queryForObject("""
                select is_nullable from information_schema.columns
                where table_schema = ? and table_name = 'escrow_account' and column_name = 'adapter_settings'
                """, String.class, SCHEMA)).isEqualTo("NO");
        jdbc.execute("drop schema " + SCHEMA + " cascade");
    }
}
