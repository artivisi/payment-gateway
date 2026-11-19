package com.artivisi.paymentgateway.dto;

/**
 * Why an inquiry found nothing payable. Adapters map each reason to their bank's response; the
 * set is closed, so a bank table that covers every constant covers every inquiry refusal.
 */
public enum InquiryRejection {
    /** No VA of this number has ever existed in the escrow. */
    VA_NOT_FOUND,
    /** The number exists, but no generation is ACTIVE and the newest one's charge is still owed. */
    VA_RETIRED,
    /** The charge behind the number is paid. */
    CHARGE_PAID,
    /** The charge behind the number is cancelled. */
    CHARGE_CANCELLED,
    /** The charge is past its {@code expiresAt}. Expiry is soft: the charge status is not changed. */
    CHARGE_EXPIRED
}
