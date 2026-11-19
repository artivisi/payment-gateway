package com.artivisi.paymentgateway.adapter.spi;

import com.artivisi.paymentgateway.entity.EscrowAccount;

import java.security.KeyFactory;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Checks an escrow's adapter settings against what its adapter declares.
 *
 * <p>Every refusal names the escrow, the provider and the key, because the person reading it is an
 * operator at the admin form or a deploy log, and "invalid configuration" tells them nothing.
 */
public final class AdapterSettings {

    private AdapterSettings() {
    }

    /** Full check, for an escrow that is or is about to be enabled: required settings must be present. */
    public static void requireComplete(EscrowAccount escrow, BankAdapter adapter) {
        check(escrow, adapter, true);
    }

    /**
     * Check for a disabled escrow: unknown keys and malformed values are refused, missing required
     * ones are not yet, so an operator can record settings before the bank has supplied all of them.
     */
    public static void requireWellFormed(EscrowAccount escrow, BankAdapter adapter) {
        check(escrow, adapter, false);
    }

    /**
     * The settings to store after an edit. A secret left blank keeps its stored value, the same rule
     * as the escrow's client secret: the form never shows a secret, so blank means "unchanged". Any
     * other blank value removes the setting.
     */
    public static Map<String, String> merge(Map<String, String> stored, Map<String, String> submitted,
                                            BankAdapter adapter) {
        Set<String> secretKeys = adapter.settings().stream()
                .filter(SettingSpec::secret).map(SettingSpec::key).collect(Collectors.toSet());
        Map<String, String> merged = new HashMap<>();
        submitted.forEach((key, value) -> {
            if (value != null && !value.isBlank()) {
                merged.put(key, value.strip());
            }
        });
        for (String key : secretKeys) {
            if (!merged.containsKey(key) && stored.containsKey(key)) {
                merged.put(key, stored.get(key));
            }
        }
        return merged;
    }

    private static void check(EscrowAccount escrow, BankAdapter adapter, boolean requireAll) {
        Map<String, String> values = escrow.getAdapterSettings();
        List<SettingSpec> specs = adapter.settings();
        Set<String> declared = specs.stream().map(SettingSpec::key).collect(Collectors.toSet());
        Set<String> unknown = new TreeSet<>(values.keySet());
        unknown.removeAll(declared);
        if (!unknown.isEmpty()) {
            throw refusal(escrow, "carries settings provider '" + escrow.getProvider()
                    + "' does not declare: " + unknown + "; declared: " + new TreeSet<>(declared));
        }
        for (SettingSpec spec : specs) {
            String value = values.get(spec.key());
            if (value == null || value.isBlank()) {
                if (requireAll && spec.required()) {
                    throw refusal(escrow, "setting " + spec.key() + " is required by provider '"
                            + escrow.getProvider() + "' (" + spec.description() + ")");
                }
                continue;
            }
            String problem = problem(spec, value);
            if (problem != null) {
                // The value itself is never echoed: it may be a secret.
                throw refusal(escrow, "setting " + spec.key() + " " + problem);
            }
        }
    }

    private static String problem(SettingSpec spec, String value) {
        try {
            switch (spec.type()) {
                case STRING -> { }
                case INTEGER -> Long.parseLong(value);
                case DURATION -> Duration.parse(value);
                case ENUM -> {
                    if (!spec.allowed().contains(value)) {
                        return "must be one of " + spec.allowed();
                    }
                }
                case PEM_PUBLIC_KEY -> parsePublicKey(value);
            }
            return null;
        } catch (RuntimeException e) {
            return "is not a valid " + spec.type();
        }
    }

    private static void parsePublicKey(String pem) {
        String base64 = pem.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        X509EncodedKeySpec spec = new X509EncodedKeySpec(Base64.getDecoder().decode(base64));
        for (String algorithm : List.of("RSA", "EC")) {
            try {
                KeyFactory.getInstance(algorithm).generatePublic(spec);
                return;
            } catch (Exception ignored) {
                // try the next algorithm
            }
        }
        throw new IllegalArgumentException("not an RSA or EC public key");
    }

    private static IllegalArgumentException refusal(EscrowAccount escrow, String detail) {
        return new IllegalArgumentException("Escrow " + escrow.getCode() + " " + detail);
    }
}
