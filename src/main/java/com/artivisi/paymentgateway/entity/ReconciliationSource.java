package com.artivisi.paymentgateway.entity;

/** How a reconciliation run got its settlement credits. */
public enum ReconciliationSource {
    /** Supplied by an operator: an uploaded file or a management API call. */
    IMPORT,
    /** Fetched from the bank by a {@code SettlementSource}, on schedule or on request. */
    PULL
}
