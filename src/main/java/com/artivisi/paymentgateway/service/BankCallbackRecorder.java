package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.adapter.spi.CallbackShape;
import com.artivisi.paymentgateway.entity.BankCallback;
import com.artivisi.paymentgateway.exception.InvalidRequestException;
import com.artivisi.paymentgateway.repository.BankCallbackRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Keeps what the bank actually sent, and says so when it sends something we do not model.
 *
 * <p>A typed DTO discards unknown properties without a word. One bank sent an unmodelled journal number on
 * every payment notification from launch until 2026-08-25 and nothing in this system saw it; it came
 * to light only because the legacy service being retired logged raw request text. This exists so the
 * next such field is visible the first time it arrives.
 */
@Service
public class BankCallbackRecorder {

    private static final Logger log = LoggerFactory.getLogger(BankCallbackRecorder.class);

    private static final String REDACTED = "<redacted>";

    private final BankCallbackRepository repository;
    private final ObjectMapper objectMapper;

    public BankCallbackRecorder(BankCallbackRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    /**
     * Record the message and return it as {@code type}.
     *
     * <p>Runs in its own transaction so the record survives whatever the caller does next: a payment
     * that is rejected, or one that fails halfway, is exactly the message someone will want to read
     * afterwards. Recording must never be the reason a callback fails, so a failure here is logged
     * and swallowed — losing the copy is bad, refusing the bank's money because we could not file it
     * is worse.
     *
     * <p>{@code sourceIp} is the caller's address as the allowlist saw it ({@code getRemoteAddr()},
     * which honours the trusted proxy's forwarded headers). It is required: an adapter that cannot
     * say where a payment came from is a coding error, and is refused before anything is processed.
     *
     * <p>{@code shape} is the adapter's statement of what in the message is secret and where its
     * number and reference are. A table of raw bank messages is the easiest place to break "never
     * log secrets or signatures" by accident, and nothing here can tell a signature from any other
     * string, so it is required too.
     */
    public <T> T record(String provider, String sourceIp, String rawBody, Class<T> type, CallbackShape shape) {
        if (sourceIp == null || sourceIp.isBlank()) {
            throw new IllegalArgumentException(provider + " callback recorded without a source IP");
        }
        if (shape == null) {
            throw new IllegalArgumentException(provider + " callback recorded without a CallbackShape");
        }
        JsonNode tree;
        try {
            tree = objectMapper.readTree(rawBody);
        } catch (RuntimeException e) {
            throw new InvalidRequestException("unparseable " + provider + " callback: " + e.getMessage());
        }
        try {
            save(provider, sourceIp, tree, unknownFields(tree, type), shape);
        } catch (RuntimeException e) {
            log.error("Could not record the {} callback; processing it anyway", provider, e);
        }
        return objectMapper.treeToValue(tree, type);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    protected void save(String provider, String sourceIp, JsonNode tree, List<String> unknown, CallbackShape shape) {
        if (!unknown.isEmpty()) {
            // Loud, but not fatal. Refusing a real payment because the bank added a field would be a
            // far worse failure than not modelling it yet.
            log.warn("{} sent field(s) this gateway does not model: {} — recorded in bank_callback",
                    provider, String.join(", ", unknown));
        }
        JsonNode redacted = tree.deepCopy();
        redact(redacted, shape.secretFields());
        BankCallback row = new BankCallback();
        row.setProvider(provider);
        row.setReceivedAt(Instant.now());
        row.setSourceIp(sourceIp);
        row.setAction(text(tree, shape.actionField()));
        row.setVaNumber(text(tree, shape.vaNumberField()));
        row.setBankReference(text(tree, shape.bankReferenceField()));
        row.setPayload(redacted.toString());
        row.setUnknownFields(unknown.isEmpty() ? null : String.join(",", unknown));
        repository.save(row);
    }

    /** Property names present in the message that {@code type} has no component for. */
    private static List<String> unknownFields(JsonNode tree, Class<?> type) {
        Set<String> known = type.isRecord()
                ? Arrays.stream(type.getRecordComponents()).map(c -> c.getName()).collect(Collectors.toSet())
                : Set.of();
        List<String> unknown = new ArrayList<>();
        for (java.util.Map.Entry<String, JsonNode> property : tree.properties()) {
            if (!known.contains(property.getKey())) {
                unknown.add(property.getKey());
            }
        }
        return unknown;
    }

    /** Replaces every property named in {@code secret}, wherever in the message it sits. */
    private static void redact(JsonNode node, Set<String> secret) {
        if (node instanceof ObjectNode object) {
            for (String name : List.copyOf(object.propertyNames())) {
                if (secret.contains(name)) {
                    object.put(name, REDACTED);
                } else {
                    redact(object.get(name), secret);
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                redact(element, secret);
            }
        }
    }

    private static String text(JsonNode tree, String field) {
        if (field == null) {
            return null;
        }
        JsonNode n = tree.get(field);
        // Stripped: some banks pad a number with spaces, and the column is searched by the bare value.
        return n == null || n.isNull() ? null : n.asString().strip();
    }
}
