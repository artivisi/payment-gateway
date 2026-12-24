package com.artivisi.paymentgateway.dto;

import com.artivisi.paymentgateway.entity.ChargeType;

import java.math.BigDecimal;

/**
 * What the gateway knows about a bill when a bank asks; the adapter turns it into the bank's
 * message.
 *
 * <p>{@code payableAmount} is what the bank should offer the payer, and the only amount an
 * adapter needs for that: for a CLOSED charge what is still owed ({@code totalAmount -
 * cumulativePaid}, shared across sibling VAs), for an OPEN charge its nominal {@code totalAmount}
 * whatever has been paid.
 *
 * <p>{@code remainingAmount} is what is still owed, and is null for an OPEN charge: it has no
 * ceiling, so nothing remains of it. An adapter must not compute one from the other fields.
 */
public record InquiryResult(
        String vaNumber,
        String billNumber,
        String payerName,
        String description,
        ChargeType chargeType,
        BigDecimal totalAmount,
        BigDecimal remainingAmount,
        BigDecimal cumulativePaid,
        BigDecimal payableAmount
) {
}
