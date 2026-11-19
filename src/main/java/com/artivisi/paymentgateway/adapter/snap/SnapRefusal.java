package com.artivisi.paymentgateway.adapter.snap;

/**
 * A request the SNAP layer refused before any business logic ran: authentication, a header, the
 * timestamp window, a reused {@code X-EXTERNAL-ID}. Carries the HTTP status and SNAP case code; the
 * adapter adds its service code to form the seven-digit response code.
 */
public class SnapRefusal extends RuntimeException {

    private final int httpStatus;
    private final String caseCode;

    public SnapRefusal(int httpStatus, String caseCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.caseCode = caseCode;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String responseCode(String service) {
        return SnapResponseCode.of(httpStatus, service, caseCode);
    }
}
