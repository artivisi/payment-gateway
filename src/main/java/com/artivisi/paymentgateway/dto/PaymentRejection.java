package com.artivisi.paymentgateway.dto;

/**
 * Why a payment notification was refused. A VA unknown to the escrow is not here: it stays a
 * {@link com.artivisi.paymentgateway.exception.NotFoundException}, the one payment refusal that
 * is about the number rather than the charge.
 */
public enum PaymentRejection {
    /** The newest generation of the number is retired and its charge is still owed. */
    VA_RETIRED,
    /** A CLOSED charge already settled: a second payment is a duplicate or an overpayment. */
    CHARGE_PAID,
    CHARGE_CANCELLED,
    /** The charge is past its {@code expiresAt}. */
    CHARGE_EXPIRED,
    /** A CLOSED charge paid with anything other than its exact amount. */
    AMOUNT_MISMATCH,
    /** Zero, negative or missing amount. */
    AMOUNT_NOT_POSITIVE
}
