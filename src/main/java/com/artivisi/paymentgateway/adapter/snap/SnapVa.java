package com.artivisi.paymentgateway.adapter.snap;

import com.artivisi.paymentgateway.entity.ChargeType;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * SNAP Virtual Account messages (services 24 inquiry, 25 payment, 73 token) with the standard's
 * fields, and the conversions every SNAP VA adapter needs. Fields a particular bank adds or insists
 * on beyond the standard belong to that bank's adapter.
 */
@SnapSpec({"snap.data.va.inquiry", "snap.data.va.payment"})
public final class SnapVa {

    private SnapVa() {
    }

    /**
     * The number without padding. SNAP 1.0.2 pads {@code partnerServiceId} and {@code virtualAccountNo}
     * with leading spaces; responses echo the bank's own padded values back, so only lookups strip.
     */
    public static String stripPadding(String value) {
        return value == null ? null : value.replaceAll("\\s", "");
    }

    /** {@code virtualAccountTrxType}: a CLOSED charge is paid once in full, an OPEN one any number of times. */
    public static String trxType(ChargeType type) {
        return switch (type) {
            case CLOSED -> "C";
            case OPEN -> "O";
        };
    }

    /** ISO 4217 amount with two decimals, as SNAP writes every amount. */
    public static Amount idr(BigDecimal value) {
        return new Amount(value.setScale(2, RoundingMode.UNNECESSARY).toPlainString(), "IDR");
    }

    private static void requireVaNumber(String partnerServiceId, String customerNo, String virtualAccountNo) {
        SnapFields.paddedDigits("partnerServiceId", partnerServiceId, 8);
        SnapFields.paddedDigits("customerNo", customerNo, 20);
        SnapFields.paddedDigits("virtualAccountNo", virtualAccountNo, 28);
    }

    public record Amount(String value, String currency) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TokenResponse(String responseCode, String responseMessage, String accessToken,
                                String tokenType, String expiresIn) {
    }

    /** A refusal: SNAP allows a response with the code and message alone. */
    public record Refusal(String responseCode, String responseMessage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InquiryRequest(String partnerServiceId, String customerNo, String virtualAccountNo,
                                 String inquiryRequestId) {

        /** The fields the standard marks mandatory, in its order. */
        public void requireValid() {
            requireVaNumber(partnerServiceId, customerNo, virtualAccountNo);
            SnapFields.text("inquiryRequestId", inquiryRequestId, 128);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InquiryData(String partnerServiceId, String customerNo, String virtualAccountNo,
                              String virtualAccountName, String inquiryRequestId, Amount totalAmount,
                              String virtualAccountTrxType, String inquiryStatus) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InquiryResponse(String responseCode, String responseMessage, InquiryData virtualAccountData) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PaymentRequest(String partnerServiceId, String customerNo, String virtualAccountNo,
                                 String virtualAccountName, String trxId, String paymentRequestId,
                                 Amount paidAmount, String trxDateTime, String referenceNo,
                                 String journalNum, String flagAdvise, String channelCode) {

        /**
         * The fields the standard marks mandatory, in its order, and the amount they carry. References
         * it marks optional are the adapter's to insist on. {@code channelCode} is a Number in the
         * standard, but banks send it quoted with leading zeros ("004"), so it is kept as text.
         */
        public BigDecimal requireValid() {
            requireVaNumber(partnerServiceId, customerNo, virtualAccountNo);
            SnapFields.text("paymentRequestId", paymentRequestId, 128);
            return SnapFields.amount("paidAmount", paidAmount);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PaymentData(String partnerServiceId, String customerNo, String virtualAccountNo,
                              String virtualAccountName, String paymentRequestId, Amount paidAmount,
                              String trxDateTime, String referenceNo, String paymentFlagStatus) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PaymentResponse(String responseCode, String responseMessage, PaymentData virtualAccountData) {
    }
}
