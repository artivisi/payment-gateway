package com.artivisi.paymentgateway.adapter.snap;

/**
 * A request the SNAP layer refused before any business logic ran: authentication, a header, the
 * timestamp window, a reused {@code X-EXTERNAL-ID}. Carries the HTTP status and SNAP case code; the
 * adapter adds its service code to form the seven-digit response code.
 *
 * <p>The message is the standard's wording. A bank that insists on its own words for the same case
 * maps {@link #httpStatus()}, {@link #caseCode()} and {@link #field()} instead of parsing the message.
 */
public class SnapRefusal extends RuntimeException {

    private final int httpStatus;
    private final String caseCode;
    private final String field;

    public SnapRefusal(int httpStatus, String caseCode, String message) {
        this(httpStatus, caseCode, message, null);
    }

    private SnapRefusal(int httpStatus, String caseCode, String message, String field) {
        super(message);
        this.field = field;
        this.httpStatus = httpStatus;
        this.caseCode = caseCode;
    }

    /** Case 02: a mandatory header or body field is absent or blank. */
    public static SnapRefusal missingField(String field) {
        return new SnapRefusal(400, "02", "Invalid Mandatory Field " + field, field);
    }

    /** Case 01: a header or body field is present but not in its declared form. */
    public static SnapRefusal invalidFormat(String field) {
        return new SnapRefusal(400, "01", "Invalid Field Format " + field, field);
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String caseCode() {
        return caseCode;
    }

    /** The header or field at fault, or null when the refusal is not about one. */
    public String field() {
        return field;
    }

    public String responseCode(String service) {
        return SnapResponseCode.of(httpStatus, service, caseCode);
    }
}
