package com.artivisi.paymentgateway.config;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.TreeMap;

/**
 * Stores an escrow's adapter settings as one encrypted JSON document.
 *
 * <p>Encrypted whole because which keys are secret is known only to the adapter that declared them,
 * and a converter cannot ask it. The settings are read per escrow and never queried by content, so
 * nothing is lost by not storing them as {@code jsonb}. Encryption goes through {@link SecretConverter},
 * which refuses to run without a cipher rather than write plaintext.
 */
@Converter
public class AdapterSettingsConverter implements AttributeConverter<Map<String, String>, String> {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<TreeMap<String, String>> MAP = new TypeReference<>() { };

    private final SecretConverter secrets = new SecretConverter();

    @Override
    public String convertToDatabaseColumn(Map<String, String> attribute) {
        if (attribute == null) {
            throw new IllegalStateException("adapter settings are never null; an adapter with none has an empty map");
        }
        return secrets.convertToDatabaseColumn(JSON.writeValueAsString(new TreeMap<>(attribute)));
    }

    @Override
    public Map<String, String> convertToEntityAttribute(String dbData) {
        if (dbData == null) {
            throw new IllegalStateException("adapter_settings is null; the column is NOT NULL");
        }
        return JSON.readValue(secrets.convertToEntityAttribute(dbData), MAP);
    }
}
