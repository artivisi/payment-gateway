package com.artivisi.paymentgateway.entity;

public enum DiscrepancyType {
    /** Settlement credit matched a payment but amounts differ. */
    AMOUNT_MISMATCH,
    /** Bank settled a credit the gateway never recorded; recovered (payment created + webhook forwarded). */
    PAID_NOT_NOTIFIED_RECOVERED,
    /**
     * Bank settled a credit the gateway never recorded, and the run was report-only so no payment was
     * created. Distinct from RECOVERED because the money is still unapplied and someone has to act.
     */
    PAID_NOT_NOTIFIED_REPORTED,
    /** Gateway recorded a payment the bank did not settle. */
    NOTIFIED_NOT_SETTLED,
    /** Two settlement credits share the same reference. */
    DUPLICATE,
    /** Settlement credit for a VA number unknown to this escrow. */
    UNMATCHED_CREDIT,
    /** Paid-not-notified credit that could not be recovered (e.g. charge cancelled / amount rule). */
    RECOVERY_FAILED,
    /**
     * The bank settled a payment the gateway has reversed. Not a match: the charge is unpaid again
     * here and at the consumer, yet the money is in the settlement account.
     */
    SETTLED_AFTER_REVERSAL
}
