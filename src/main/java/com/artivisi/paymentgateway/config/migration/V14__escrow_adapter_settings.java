package com.artivisi.paymentgateway.config.migration;

import com.artivisi.paymentgateway.config.AdapterSettingsConverter;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Adds {@code escrow_account.adapter_settings}: the settings an escrow's adapter declares it needs
 * beyond the columns every escrow has, as one encrypted JSON document.
 *
 * <p>A Java migration because every existing escrow needs an <em>encrypted</em> empty document, and
 * the key lives in the application, not in SQL. No adapter declared settings before this version, so
 * empty is the only correct value for every existing row; it is written explicitly rather than read
 * as a meaning of NULL. Runs as a Spring bean so the converter's cipher is initialised first
 * ({@code SecretCipher} registers itself before Flyway is handed this bean).
 */
@Component
public class V14__escrow_adapter_settings extends BaseJavaMigration {

    private final AdapterSettingsConverter converter;

    public V14__escrow_adapter_settings(com.artivisi.paymentgateway.config.SecretCipher cipherReady) {
        // The parameter only orders bean creation: the converter encrypts through the cipher that
        // SecretCipher registers in its @PostConstruct.
        this.converter = new AdapterSettingsConverter();
    }

    @Override
    public void migrate(Context context) throws Exception {
        try (Statement ddl = context.getConnection().createStatement()) {
            ddl.execute("alter table escrow_account add column adapter_settings text");
        }
        List<String> ids = new ArrayList<>();
        try (Statement select = context.getConnection().createStatement();
             ResultSet rows = select.executeQuery("select id from escrow_account")) {
            while (rows.next()) {
                ids.add(rows.getString(1));
            }
        }
        try (PreparedStatement update = context.getConnection()
                .prepareStatement("update escrow_account set adapter_settings = ? where id = ?")) {
            for (String id : ids) {
                update.setString(1, converter.convertToDatabaseColumn(Map.of()));
                update.setString(2, id);
                update.executeUpdate();
            }
        }
        try (Statement ddl = context.getConnection().createStatement()) {
            ddl.execute("alter table escrow_account alter column adapter_settings set not null");
            ddl.execute("comment on column escrow_account.adapter_settings is "
                    + "'Settings the escrow''s adapter declares (BankAdapter.settings()), one AES-GCM encrypted JSON document.'");
        }
    }
}
