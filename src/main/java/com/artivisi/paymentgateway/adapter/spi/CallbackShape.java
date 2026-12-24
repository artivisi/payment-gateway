package com.artivisi.paymentgateway.adapter.spi;

import java.util.Set;

/**
 * What an adapter tells the callback recorder about its bank's message, because only the adapter
 * knows: which properties must never be stored, and which carry the values a stored message is
 * later searched by.
 *
 * <p>{@code secretFields} are replaced before the message is stored, at any depth. Name every
 * property derived from a shared key or a private one: a signature, a checksum, a MAC, a token. A
 * bank that signs in a header has none in the body and says so with an empty set — there is no
 * default, because a recorder that assumed a name stored every other bank's signature as sent.
 *
 * <p>{@code actionField}, {@code vaNumberField} and {@code bankReferenceField} name top-level
 * properties copied into the record's indexed columns. Null means this message has no such
 * property, and the column is left null.
 */
public record CallbackShape(Set<String> secretFields, String actionField, String vaNumberField,
                            String bankReferenceField) {

    public CallbackShape {
        if (secretFields == null) {
            throw new IllegalArgumentException(
                    "secretFields is required; a message with nothing to redact declares an empty set");
        }
        secretFields = Set.copyOf(secretFields);
    }
}
