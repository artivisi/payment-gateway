package com.artivisi.paymentgateway.adapter.snap;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/**
 * Field checks for SNAP request bodies. A missing mandatory field is case 02 and a malformed one case
 * 01, each naming the field, before any charge is looked up: otherwise a request without a VA number
 * would be answered "bill not found", which sends the bank looking for the wrong fault.
 */
public final class SnapFields {

    /** Left-padded with spaces, digits otherwise: {@code partnerServiceId}, {@code virtualAccountNo}. */
    private static final Pattern PADDED_DIGITS = Pattern.compile(" *[0-9]+");
    /** ISO 4217 amount as SNAP writes it: up to 16 digits and always two decimals. */
    private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,16}\\.[0-9]{2}");
    private static final String CURRENCY = "IDR";

    private SnapFields() {
    }

    /** Present and not blank. */
    public static void mandatory(String field, String value) {
        if (value == null || value.isBlank()) {
            throw SnapRefusal.missingField(field);
        }
    }

    /** Mandatory, at most {@code maxLength} characters. */
    public static void text(String field, String value, int maxLength) {
        mandatory(field, value);
        if (value.length() > maxLength) {
            throw SnapRefusal.invalidFormat(field);
        }
    }

    /** Mandatory digits with optional left padding, at most {@code maxLength} characters with it. */
    public static void paddedDigits(String field, String value, int maxLength) {
        text(field, value, maxLength);
        if (!PADDED_DIGITS.matcher(value).matches()) {
            throw SnapRefusal.invalidFormat(field);
        }
    }

    /** Mandatory rupiah amount. Zero passes: whether an amount is payable is core's decision. */
    public static BigDecimal amount(String field, SnapVa.Amount amount) {
        if (amount == null) {
            throw SnapRefusal.missingField(field);
        }
        mandatory(field + ".value", amount.value());
        mandatory(field + ".currency", amount.currency());
        if (!AMOUNT.matcher(amount.value()).matches()) {
            throw SnapRefusal.invalidFormat(field + ".value");
        }
        if (!CURRENCY.equals(amount.currency())) {
            throw SnapRefusal.invalidFormat(field + ".currency");
        }
        return new BigDecimal(amount.value());
    }
}
