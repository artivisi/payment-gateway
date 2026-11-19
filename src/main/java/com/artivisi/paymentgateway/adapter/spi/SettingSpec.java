package com.artivisi.paymentgateway.adapter.spi;

import java.util.List;
import java.util.regex.Pattern;

/**
 * One setting an adapter reads from its escrows.
 *
 * <p>Declared by the adapter, stored per escrow in {@code EscrowAccount.adapterSettings}, and checked
 * against this declaration on create, update and enable, and for every enabled escrow at startup.
 * There are no default values: a required setting is supplied or the escrow is refused.
 *
 * @param key         dotted lower-camel key, e.g. {@code snap.partnerId}
 * @param type        how the value is checked
 * @param required    whether an enabled escrow must carry it
 * @param secret      write-only: never returned by the API, never written to the audit log
 * @param allowed     the permitted values of an {@link SettingType#ENUM}; empty for every other type
 * @param description what the operator is being asked for, shown beside the field
 */
public record SettingSpec(String key, SettingType type, boolean required, boolean secret,
                          List<String> allowed, String description) {

    private static final Pattern KEY = Pattern.compile("[a-z][a-zA-Z0-9]*(\\.[a-z][a-zA-Z0-9]*)*");

    public SettingSpec {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("setting key must be dotted lower-camel: " + key);
        }
        if (type == null) {
            throw new IllegalArgumentException("setting " + key + " has no type");
        }
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("setting " + key + " has no description");
        }
        allowed = List.copyOf(allowed);
        if (type == SettingType.ENUM && allowed.isEmpty()) {
            throw new IllegalArgumentException("enum setting " + key + " lists no allowed values");
        }
        if (type != SettingType.ENUM && !allowed.isEmpty()) {
            throw new IllegalArgumentException("setting " + key + " is " + type + " and cannot list allowed values");
        }
    }
}
