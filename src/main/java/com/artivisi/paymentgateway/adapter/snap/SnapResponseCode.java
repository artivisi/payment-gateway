package com.artivisi.paymentgateway.adapter.snap;

/**
 * SNAP response codes: seven digits, {@code [HTTP status:3][service code:2][case code:2]}. The
 * service codes are the standard's; the case codes here are the generic ones every SNAP service
 * shares. Business cases a bank interprets its own way (paid, expired, invalid amount) are chosen
 * by each adapter, not here.
 */
@SnapSpec("snap.data.responsecode")
public final class SnapResponseCode {

    public static final String SERVICE_TOKEN = "73";
    public static final String SERVICE_VA_INQUIRY = "24";
    public static final String SERVICE_VA_PAYMENT = "25";

    private SnapResponseCode() {
    }

    public static String of(int httpStatus, String service, String caseCode) {
        if (service.length() != 2 || caseCode.length() != 2) {
            throw new IllegalArgumentException("service and case codes are two digits: " + service + ", " + caseCode);
        }
        return httpStatus + service + caseCode;
    }

    /** HTTP status carried in the first three digits. */
    public static int httpStatus(String responseCode) {
        return Integer.parseInt(responseCode.substring(0, 3));
    }
}
